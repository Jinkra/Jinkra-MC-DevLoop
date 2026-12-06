package dev.mcdevloop.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 探针与各加载器适配层之间的桥。
 *
 * <p>游戏的类加载器（Knot / ModLauncher / Paper 插件加载器）可能把本类再加载一份，
 * 因此适配层必须通过 {@code ClassLoader.getSystemClassLoader()} 反射拿到 {@link #HANDLERS}，
 * 且双方只交换 JDK 自带类型（Map / List / String / Number / Boolean / Function）。</p>
 *
 * <p>约定的处理器名称（均为 {@code Function<Map<String,Object>, Map<String,Object>>}）：</p>
 * <ul>
 *   <li>{@code adapter.info}      — 返回 loader、mcVersion、side 等信息</li>
 *   <li>{@code adapter.status}    — 返回运行状态（世界、玩家、TPS…）</li>
 *   <li>{@code adapter.command}   — 参数 command；在主线程执行命令并收集输出</li>
 *   <li>{@code adapter.reloadResources} — 客户端资源重载（F3+T）</li>
 *   <li>{@code adapter.reloadData}      — 数据包重载（/reload）</li>
 *   <li>{@code adapter.screenshot}      — 客户端截图，返回 path</li>
 *   <li>{@code adapter.transformClass}  — 参数 name、bytes(byte[])；返回加载器预处理后的 bytes</li>
 *   <li>{@code adapter.stop}            — 正常退出游戏/服务器</li>
 * </ul>
 * <p>探针向适配层提供：</p>
 * <ul>
 *   <li>{@code core.reload} — 执行完整重载流程，返回报告</li>
 *   <li>{@code core.emit}   — 参数 event、data；向事件流推送事件</li>
 *   <li>{@code core.info}   — 探针信息（端口、能力）</li>
 * </ul>
 */
public final class Bridge {
    public static final Map<String, Object> HANDLERS = new ConcurrentHashMap<>();

    private Bridge() {}

    @SuppressWarnings("unchecked")
    public static Function<Map<String, Object>, Map<String, Object>> handler(String name) {
        Object h = HANDLERS.get(name);
        return h instanceof Function<?, ?> f ? (Function<Map<String, Object>, Map<String, Object>>) f : null;
    }

    public static boolean has(String name) { return handler(name) != null; }

    public static Map<String, Object> call(String name, Map<String, Object> args) {
        Function<Map<String, Object>, Map<String, Object>> h = handler(name);
        if (h == null) throw new IllegalStateException("适配层未提供处理器: " + name);
        return h.apply(args);
    }
}
