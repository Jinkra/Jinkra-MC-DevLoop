package dev.mcdevloop.core;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * 类热替换：比较构建输出目录中 .class 的快照，把已加载且发生变化的类通过
 * {@link Instrumentation#redefineClasses} 换进运行中的 JVM。
 */
public final class HotSwapper {
    private static final byte[] MIXIN_DESC = "Lorg/spongepowered/asm/mixin/Mixin;".getBytes(StandardCharsets.UTF_8);

    private final Instrumentation inst;
    private final List<Path> roots;
    private final Map<String, Long> snapshot = new HashMap<>();
    private final boolean enhanced;
    private final boolean mixinAgent;

    public HotSwapper(Instrumentation inst, List<Path> roots) {
        this.inst = inst;
        this.roots = roots;
        this.enhanced = detectEnhancedRedefinition();
        this.mixinAgent = detectMixinAgent();
        Map<String, Path> files = scan();
        for (Map.Entry<String, Path> e : files.entrySet()) {
            try { snapshot.put(e.getKey(), crc(Files.readAllBytes(e.getValue()))); } catch (IOException ignored) {}
        }
    }

    public List<Path> roots() { return roots; }

    public boolean enhanced() { return enhanced; }

    public boolean mixinAgent() { return mixinAgent; }

    public int trackedClasses() { synchronized (this) { return snapshot.size(); } }

    /** JetBrains Runtime / DCEVM：允许增删方法、字段、改继承结构。 */
    private static boolean detectEnhancedRedefinition() {
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (arg.contains("AllowEnhancedClassRedefinition") && arg.startsWith("-XX:+")) return true;
            if (arg.startsWith("-XXaltjvm=dcevm")) return true;
        }
        String vm = System.getProperty("java.vm.version", "") + System.getProperty("java.vm.name", "");
        return vm.toLowerCase().contains("dcevm");
    }

    /** Mixin 的 Java agent 会在类被重定义时重新应用 Mixin，并支持热改 Mixin 类本身。 */
    private static boolean detectMixinAgent() {
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (arg.startsWith("-javaagent:") && arg.toLowerCase().contains("mixin")) return true;
        }
        return false;
    }

    private Map<String, Path> scan() {
        Map<String, Path> out = new LinkedHashMap<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    String name = rel.substring(0, rel.length() - 6).replace('/', '.');
                    if (!name.endsWith("module-info") && !name.endsWith("package-info")) out.putIfAbsent(name, p);
                });
            } catch (IOException ignored) {}
        }
        return out;
    }

    private static long crc(byte[] b) {
        CRC32 c = new CRC32();
        c.update(b);
        return c.getValue();
    }

    private static boolean isMixin(byte[] b) {
        outer:
        for (int i = 0; i <= b.length - MIXIN_DESC.length; i++) {
            for (int j = 0; j < MIXIN_DESC.length; j++) if (b[i + j] != MIXIN_DESC[j]) continue outer;
            return true;
        }
        return false;
    }

    /** 执行一次热替换并返回报告。 */
    public synchronized Map<String, Object> reload() {
        long start = System.nanoTime();
        Map<String, Path> files = scan();

        Map<String, byte[]> changed = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        Map<String, Long> newCrc = new HashMap<>();
        for (Map.Entry<String, Path> e : files.entrySet()) {
            byte[] bytes;
            try { bytes = Files.readAllBytes(e.getValue()); } catch (IOException ex) { continue; }
            long c = crc(bytes);
            Long old = snapshot.get(e.getKey());
            if (old == null) added.add(e.getKey());
            else if (old != c) changed.put(e.getKey(), bytes);
            newCrc.put(e.getKey(), c);
        }
        for (String name : snapshot.keySet()) if (!files.containsKey(name)) removed.add(name);

        // 找出已加载的类（同名类可能被多个类加载器加载）
        Map<String, List<Class<?>>> loaded = new HashMap<>();
        if (!changed.isEmpty()) {
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (changed.containsKey(c.getName())) loaded.computeIfAbsent(c.getName(), k -> new ArrayList<>()).add(c);
            }
        }

        List<String> redefined = new ArrayList<>();
        List<String> notLoaded = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        List<String> restartReasons = new ArrayList<>();
        List<ClassDefinition> defs = new ArrayList<>();
        Map<ClassDefinition, String> defNames = new HashMap<>();

        for (Map.Entry<String, byte[]> e : changed.entrySet()) {
            String name = e.getKey();
            boolean mixin = isMixin(e.getValue());
            List<Class<?>> classes = loaded.get(name);
            if (classes == null || classes.isEmpty()) {
                if (mixin) {
                    // 没有 Mixin agent 时，Mixin 类从不会被真正加载，改了也不会生效
                    failed.add(failure(name, "Mixin 类已修改，但未挂载 Mixin agent，需要重启（或启用 mixin agent）"));
                    restartReasons.add("Mixin " + name);
                } else {
                    notLoaded.add(name); // 尚未加载的类下次加载时自动使用新字节码
                }
                continue;
            }
            for (Class<?> c : classes) {
                byte[] bytes = transform(name, e.getValue(), c.getClassLoader());
                ClassDefinition d = new ClassDefinition(c, bytes);
                defs.add(d);
                defNames.put(d, name);
            }
        }

        if (!defs.isEmpty()) {
            try {
                inst.redefineClasses(defs.toArray(new ClassDefinition[0]));
                for (ClassDefinition d : defs) redefined.add(defNames.get(d));
            } catch (Throwable batchError) {
                // 批量失败时逐个重试，定位是哪个类不能热替换
                for (ClassDefinition d : defs) {
                    String name = defNames.get(d);
                    try {
                        inst.redefineClasses(d);
                        redefined.add(name);
                    } catch (Throwable t) {
                        failed.add(failure(name, describe(t)));
                        restartReasons.add(name);
                        newCrc.remove(name); // 保留旧快照，状态里持续显示“待重启”
                    }
                }
            }
        }

        // 失败的类保留旧校验值，其余全部更新到最新
        for (Map<String, Object> f : failed) {
            String n = (String) f.get("class");
            Long old = snapshot.get(n);
            if (old != null) newCrc.put(n, old);
        }
        snapshot.clear();
        snapshot.putAll(newCrc);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", failed.isEmpty());
        r.put("redefined", dedupe(redefined));
        r.put("added", added);
        r.put("removed", removed);
        r.put("notLoaded", notLoaded);
        r.put("failed", failed);
        r.put("needsRestart", !restartReasons.isEmpty());
        r.put("enhancedRedefinition", enhanced);
        r.put("mixinAgent", mixinAgent);
        r.put("millis", (System.nanoTime() - start) / 1_000_000);
        return r;
    }

    private static List<String> dedupe(List<String> l) { return new ArrayList<>(new java.util.LinkedHashSet<>(l)); }

    private byte[] transform(String name, byte[] bytes, ClassLoader loader) {
        if (!Bridge.has("adapter.transformClass")) return bytes;
        try {
            Map<String, Object> args = new HashMap<>();
            args.put("name", name);
            args.put("bytes", bytes);
            Map<String, Object> r = Bridge.call("adapter.transformClass", args);
            Object out = r == null ? null : r.get("bytes");
            return out instanceof byte[] b ? b : bytes;
        } catch (Throwable t) {
            return bytes;
        }
    }

    private Map<String, Object> failure(String name, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("class", name);
        m.put("reason", reason);
        return m;
    }

    private String describe(Throwable t) {
        String msg = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        if (t instanceof UnsupportedOperationException && !enhanced) {
            msg += "（标准 JVM 只能热替换方法体；增删方法/字段请改用 JetBrains Runtime 并加 -XX:+AllowEnhancedClassRedefinition）";
        }
        return msg;
    }
}
