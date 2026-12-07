package dev.mcdevloop.core;

import java.io.File;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/** 探针主体：串起热替换、资源/数据重载、命令执行与状态汇报。 */
public final class DevLoop {
    private static volatile DevLoop instance;

    private final EventHub hub = new EventHub(20_000);
    private final HotSwapper swapper;
    private final List<Path> resourceRoots;
    private final Map<String, Long> resourceSnapshot = new HashMap<>();
    private final ControlServer server;
    private final long startedAt = System.currentTimeMillis();
    private volatile Map<String, Object> lastReload;
    private int reloadCount;

    private DevLoop(Instrumentation inst, Map<String, String> opts) {
        hub.installStdTee();
        List<Path> classRoots = new ArrayList<>();
        List<Path> resRoots = new ArrayList<>();
        detectRoots(opts.get("watch"), classRoots, resRoots);
        if (opts.containsKey("resources")) {
            for (String p : opts.get("resources").split(File.pathSeparator)) if (!p.isBlank()) resRoots.add(Path.of(p));
        }
        this.swapper = new HotSwapper(inst, classRoots);
        this.resourceRoots = resRoots;
        snapshotResources(true);
        this.server = new ControlServer(this);

        Bridge.HANDLERS.put("core.reload", (Function<Map<String, Object>, Map<String, Object>>) this::reload);
        Bridge.HANDLERS.put("core.emit", (Function<Map<String, Object>, Map<String, Object>>) a -> {
            hub.event(String.valueOf(a.get("event")), a.get("data"));
            return Map.of("ok", true);
        });
        Bridge.HANDLERS.put("core.info", (Function<Map<String, Object>, Map<String, Object>>) a -> coreInfo());
    }

    static synchronized DevLoop start(Instrumentation inst, Map<String, String> opts) throws IOException {
        if (instance != null) return instance;
        DevLoop d = new DevLoop(inst, opts);
        int port = Integer.parseInt(opts.getOrDefault("port", "25599"));
        Path session = Path.of(opts.getOrDefault("session", ".devloop/session.json"));
        d.server.start(port, session);
        instance = d;
        System.out.println("[DevLoop] 探针已启动: http://127.0.0.1:" + d.server.port()
                + "  监视类目录 " + d.swapper.roots() + "  资源目录 " + d.resourceRoots
                + "  增强热替换=" + d.swapper.enhanced() + "  MixinAgent=" + d.swapper.mixinAgent());
        d.hub.event("agent.started", d.coreInfo());
        return d;
    }

    public EventHub hub() { return hub; }

    /** 从 classpath 中自动识别构建输出目录（Gradle / IDEA / Eclipse）。 */
    private static void detectRoots(String explicit, List<Path> classRoots, List<Path> resRoots) {
        Set<String> entries = new LinkedHashSet<>();
        if (explicit != null && !explicit.isBlank()) {
            for (String p : explicit.split(File.pathSeparator)) if (!p.isBlank()) entries.add(p);
        } else {
            for (String p : System.getProperty("java.class.path", "").split(File.pathSeparator)) entries.add(p);
            // Fabric Loom 通过该属性传递模组的输出目录分组
            String groups = System.getProperty("fabric.classPathGroups");
            if (groups != null) for (String p : groups.split("[" + File.pathSeparator + "\\n]")) entries.add(p);
        }
        for (String e : entries) {
            if (e.isBlank()) continue;
            Path p = Path.of(e).toAbsolutePath().normalize();
            if (!Files.isDirectory(p)) continue;
            String s = p.toString().replace('\\', '/');
            boolean isResources = s.contains("/build/resources/") || s.endsWith("/resources");
            boolean isClasses = s.contains("/build/classes/") || s.contains("/out/production/") || s.contains("/bin/main")
                    || (explicit != null && !isResources);
            if (isResources) { if (!resRoots.contains(p)) resRoots.add(p); }
            else if (isClasses) { if (!classRoots.contains(p)) classRoots.add(p); }
        }
    }

    /** 记录资源目录快照；返回变化的相对路径。 */
    private synchronized List<String> snapshotResources(boolean init) {
        Map<String, Long> now = new HashMap<>();
        for (Path root : resourceRoots) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(Files::isRegularFile).filter(p -> !p.toString().endsWith(".class")).forEach(p -> {
                    try {
                        CRC32 c = new CRC32();
                        c.update(Files.readAllBytes(p));
                        now.putIfAbsent(root.relativize(p).toString().replace('\\', '/'), c.getValue());
                    } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }
        List<String> changed = new ArrayList<>();
        if (!init) {
            for (Map.Entry<String, Long> e : now.entrySet()) {
                if (!e.getValue().equals(resourceSnapshot.get(e.getKey()))) changed.add(e.getKey());
            }
            for (String k : resourceSnapshot.keySet()) if (!now.containsKey(k)) changed.add(k);
        }
        resourceSnapshot.clear();
        resourceSnapshot.putAll(now);
        return changed;
    }

    /**
     * 完整重载：类热替换 → 资源重载(assets) → 数据重载(data)。
     * 参数 classes/resources/data 取值 true | false | "auto"（默认 auto：仅在对应文件变化时执行）。
     */
    public Map<String, Object> reload(Map<String, Object> args) {
        long t0 = System.nanoTime();
        hub.event("reload.started", null);
        Map<String, Object> report = new LinkedHashMap<>();

        Map<String, Object> classes = flag(args, "classes", true) ? swapper.reload() : Map.of("skipped", true);
        report.put("classes", classes);

        List<String> changedRes = snapshotResources(false);
        boolean assetsChanged = changedRes.stream().anyMatch(p -> p.startsWith("assets/"));
        boolean dataChanged = changedRes.stream().anyMatch(p -> p.startsWith("data/"));
        report.put("changedResources", changedRes);

        report.put("resources", maybeCall("adapter.reloadResources", args.get("resources"), assetsChanged));
        report.put("data", maybeCall("adapter.reloadData", args.get("data"), dataChanged));

        boolean ok = Boolean.TRUE.equals(classes.getOrDefault("ok", true))
                && okOf(report.get("resources")) && okOf(report.get("data"));
        report.put("ok", ok);
        report.put("needsRestart", Boolean.TRUE.equals(classes.get("needsRestart")));
        report.put("millis", (System.nanoTime() - t0) / 1_000_000);
        synchronized (this) {
            reloadCount++;
            lastReload = report;
        }
        hub.event("reload.finished", summary(report));
        System.out.println("[DevLoop] 重载完成: " + Json.write(summary(report)));
        return report;
    }

    private static boolean okOf(Object o) {
        return !(o instanceof Map<?, ?> m) || !Boolean.FALSE.equals(m.get("ok"));
    }

    private static Map<String, Object> summary(Map<String, Object> r) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("ok", r.get("ok"));
        s.put("needsRestart", r.get("needsRestart"));
        if (r.get("classes") instanceof Map<?, ?> c) {
            s.put("redefined", c.get("redefined") instanceof List<?> l ? l.size() : 0);
            s.put("failed", c.get("failed"));
        }
        s.put("changedResources", r.get("changedResources") instanceof List<?> l ? l.size() : 0);
        s.put("millis", r.get("millis"));
        return s;
    }

    private Map<String, Object> maybeCall(String handler, Object mode, boolean changed) {
        boolean run = mode == null || "auto".equals(mode) ? changed : Boolean.TRUE.equals(mode) || "true".equals(mode);
        Map<String, Object> r = new LinkedHashMap<>();
        if (!run) { r.put("skipped", true); return r; }
        if (!Bridge.has(handler)) { r.put("skipped", true); r.put("reason", "当前环境不支持"); return r; }
        try {
            return Bridge.call(handler, new HashMap<>());
        } catch (Throwable t) {
            r.put("ok", false);
            r.put("error", t.toString());
            return r;
        }
    }

    private static boolean flag(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v == null) return def;
        return Boolean.TRUE.equals(v) || "true".equals(v) || "auto".equals(v);
    }

    public Map<String, Object> command(String command, long waitMs) {
        Map<String, Object> a = new HashMap<>();
        a.put("command", command);
        a.put("waitMs", waitMs);
        return adapterCall("adapter.command", a);
    }

    public Map<String, Object> adapterCall(String name, Map<String, Object> args) {
        if (!Bridge.has(name)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", Bridge.has("adapter.info") ? "当前环境不支持该操作: " + name : "游戏端适配模组尚未加载（游戏可能还在启动中）");
            return r;
        }
        return Bridge.call(name, args);
    }

    private Map<String, Object> coreInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("port", server.port());
        m.put("pid", ProcessHandle.current().pid());
        m.put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        m.put("enhancedRedefinition", swapper.enhanced());
        m.put("mixinAgent", swapper.mixinAgent());
        m.put("classRoots", swapper.roots().stream().map(Path::toString).toList());
        m.put("resourceRoots", resourceRoots.stream().map(Path::toString).toList());
        m.put("trackedClasses", swapper.trackedClasses());
        m.put("uptimeMs", System.currentTimeMillis() - startedAt);
        return m;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("agent", coreInfo());
        Map<String, Object> adapter;
        if (Bridge.has("adapter.status")) {
            try { adapter = Bridge.call("adapter.status", new HashMap<>()); }
            catch (Throwable t) { adapter = Map.of("error", t.toString()); }
        } else {
            adapter = Map.of("state", "starting", "note", "适配模组尚未加载");
        }
        if (Bridge.has("adapter.info")) {
            Map<String, Object> merged = new LinkedHashMap<>(Bridge.call("adapter.info", new HashMap<>()));
            merged.putAll(adapter);
            adapter = merged;
        }
        m.put("game", adapter);
        synchronized (this) {
            m.put("reloadCount", reloadCount);
            m.put("lastReload", lastReload == null ? null : summary(lastReload));
        }
        m.put("lastSeq", hub.lastSeq());
        return m;
    }
}
