package dev.mcdevloop.common;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * 通过系统类加载器访问探针的 Bridge.HANDLERS，避免游戏类加载器重复加载探针类。
 * 只交换 JDK 类型。探针未挂载时所有操作静默跳过。
 */
public final class AgentBridge {
    private static final Map<String, Object> HANDLERS = lookup();

    private AgentBridge() {}

    @SuppressWarnings("unchecked")
    private static Map<String, Object> lookup() {
        try {
            Class<?> c = Class.forName("dev.mcdevloop.core.Bridge", true, ClassLoader.getSystemClassLoader());
            return (Map<String, Object>) c.getField("HANDLERS").get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean available() { return HANDLERS != null; }

    public static void register(String name, Function<Map<String, Object>, Map<String, Object>> handler) {
        if (HANDLERS != null) HANDLERS.put(name, handler);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> call(String name, Map<String, Object> args) {
        if (HANDLERS == null) throw new IllegalStateException("DevLoop 探针未挂载（缺少 -javaagent:devloop-agent.jar）");
        Object h = HANDLERS.get(name);
        if (!(h instanceof Function<?, ?> f)) throw new IllegalStateException("探针未提供: " + name);
        return ((Function<Map<String, Object>, Map<String, Object>>) f).apply(args == null ? new HashMap<>() : args);
    }

    public static void emit(String event, Object data) {
        if (HANDLERS == null || !HANDLERS.containsKey("core.emit")) return;
        Map<String, Object> a = new HashMap<>();
        a.put("event", event);
        a.put("data", data);
        try { call("core.emit", a); } catch (Throwable ignored) {}
    }
}
