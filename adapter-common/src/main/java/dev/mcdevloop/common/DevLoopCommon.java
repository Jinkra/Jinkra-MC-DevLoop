package dev.mcdevloop.common;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.repository.PackRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 与加载器无关的服务端适配逻辑（1.21.x 官方映射）。
 * 各加载器只需把自己的事件转发到这里的 on* 方法，并在初始化时调用 {@link #init}。
 */
public final class DevLoopCommon {
    public static final Logger LOG = LoggerFactory.getLogger("DevLoop");
    public static volatile MinecraftServer server;
    /** 客户端提供的额外状态（屏幕、FPS、玩家坐标等）。 */
    public static volatile Supplier<Map<String, Object>> clientStatus;
    private static volatile Supplier<Map<String, Object>> loaderInfo = HashMap::new;
    private static volatile boolean clientSide;

    private DevLoopCommon() {}

    /**
     * @param info     加载器信息：loader、loaderVersion、mods 等
     * @param isClient 是否为客户端环境
     */
    public static void init(Supplier<Map<String, Object>> info, boolean isClient) {
        loaderInfo = info;
        clientSide = isClient;
        if (!AgentBridge.available()) {
            LOG.warn("[DevLoop] 未检测到探针 (-javaagent:devloop-agent.jar)，热重载与远程控制不可用");
        }
        AgentBridge.register("adapter.info", a -> info());
        AgentBridge.register("adapter.status", a -> status());
        AgentBridge.register("adapter.command", DevLoopCommon::command);
        AgentBridge.register("adapter.reloadData", a -> reloadData());
        if (!isClient) {
            AgentBridge.register("adapter.stop", a -> {
                MinecraftServer s = server;
                if (s == null) return Results.error("服务器未运行");
                s.execute(() -> s.halt(false));
                return Results.ok();
            });
        }
        AgentBridge.emit("adapter.ready", info());
    }

    // ------------------------------------------------------------------ 事件

    public static void onServerStarted(MinecraftServer s) {
        server = s;
        AgentBridge.emit("server.started", Map.of("dedicated", s.isDedicatedServer()));
    }

    public static void onServerStopping() {
        server = null;
        AgentBridge.emit("server.stopping", null);
    }

    public static void onDataReloaded(boolean success) {
        AgentBridge.emit("data.reloaded", Map.of("success", success));
    }

    public static void onPlayerJoined(String name) {
        AgentBridge.emit("player.joined", Map.of("name", name));
    }

    // ------------------------------------------------------------------ 处理器

    public static Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mcVersion", SharedConstants.getCurrentVersion().getName());
        m.put("side", clientSide ? "client" : "server");
        m.putAll(loaderInfo.get());
        return m;
    }

    public static Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        MinecraftServer s = server;
        if (s == null) {
            m.put("state", clientSide ? "menu" : "starting");
        } else {
            m.put("state", "running");
            double mspt = s.getAverageTickTimeNanos() / 1_000_000.0;
            m.put("mspt", Math.round(mspt * 100) / 100.0);
            m.put("tps", Math.round(Math.min(20.0, 1000.0 / Math.max(mspt, 1e-3)) * 100) / 100.0);
            m.put("tick", s.getTickCount());
            List<String> players = new ArrayList<>();
            for (ServerPlayer p : s.getPlayerList().getPlayers()) players.add(p.getGameProfile().getName());
            m.put("players", players);
            m.put("world", s.getWorldData().getLevelName());
        }
        Supplier<Map<String, Object>> cs = clientStatus;
        if (cs != null) {
            try { m.put("client", cs.get()); } catch (Throwable t) { m.put("client", Map.of("error", t.toString())); }
        }
        return m;
    }

    /** 在服务器主线程执行命令并收集反馈。参数：command、as（server/玩家名，默认自动）、waitMs。 */
    public static Map<String, Object> command(Map<String, Object> a) {
        MinecraftServer s = server;
        if (s == null) return Results.error("没有运行中的世界/服务器（客户端请先进入存档）");
        String cmd = String.valueOf(a.getOrDefault("command", "")).trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        if (cmd.isEmpty()) return Results.error("命令为空");
        long waitMs = a.get("waitMs") instanceof Number n ? n.longValue() : 0;
        String as = String.valueOf(a.getOrDefault("as", "auto"));

        List<String> output = Collections.synchronizedList(new ArrayList<>());
        int[] result = {0};
        boolean[] success = {false};
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component c) { output.add(c.getString()); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        final String finalCmd = cmd;
        try {
            CompletableFuture<Void> f = s.submit(() -> {
                CommandSourceStack base = s.createCommandSourceStack();
                List<ServerPlayer> players = s.getPlayerList().getPlayers();
                if (!"server".equals(as)) {
                    ServerPlayer p = "auto".equals(as)
                            ? (players.size() == 1 ? players.get(0) : null)
                            : s.getPlayerList().getPlayerByName(as);
                    if (p == null && !"auto".equals(as)) throw new IllegalArgumentException("找不到玩家: " + as);
                    if (p != null) base = p.createCommandSourceStack();
                }
                CommandSourceStack stack = base.withSource(sink).withPermission(4)
                        .withCallback((ok, r) -> { success[0] = ok; result[0] = r; });
                s.getCommands().performPrefixedCommand(stack, finalCmd);
            });
            f.get(30, TimeUnit.SECONDS);
            if (waitMs > 0) Thread.sleep(Math.min(waitMs, 120_000));
        } catch (Throwable t) {
            return Results.error(t);
        }
        Map<String, Object> r = Results.ok();
        r.put("success", success[0]);
        r.put("result", result[0]);
        synchronized (output) { r.put("output", new ArrayList<>(output)); }
        return r;
    }

    /** 等价于 /reload，但会等待重载完成并返回结果。 */
    public static Map<String, Object> reloadData() {
        MinecraftServer s = server;
        if (s == null) return Results.error("没有运行中的世界/服务器，数据包无需重载");
        long t0 = System.nanoTime();
        try {
            CompletableFuture<Void> f = s.submit((Supplier<CompletableFuture<Void>>) () -> {
                PackRepository repo = s.getPackRepository();
                Collection<String> ids = new ArrayList<>(repo.getSelectedIds());
                return s.reloadResources(ids);
            }).thenCompose(x -> x);
            f.get(120, TimeUnit.SECONDS);
        } catch (Throwable t) {
            return Results.error(t);
        }
        Map<String, Object> r = Results.ok();
        r.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return r;
    }

    // ------------------------------------------------------------------ /dev 命令

    public static void registerCommands(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("dev").requires(src -> src.hasPermission(2))
                .then(Commands.literal("reload").executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    if (!AgentBridge.available()) {
                        src.sendFailure(Component.literal("DevLoop 探针未挂载"));
                        return 0;
                    }
                    src.sendSuccess(() -> Component.literal("§e[DevLoop] 正在重载…"), false);
                    Thread t = new Thread(() -> {
                        Map<String, Object> r;
                        try { r = AgentBridge.call("core.reload", new HashMap<>()); }
                        catch (Throwable e) { r = Results.error(e); }
                        Map<String, Object> rr = r;
                        src.getServer().execute(() -> src.sendSuccess(() -> Component.literal(describe(rr)), false));
                    }, "DevLoop-Reload");
                    t.setDaemon(true);
                    t.start();
                    return 1;
                }))
                .then(Commands.literal("status").executes(ctx -> {
                    Map<String, Object> st = status();
                    ctx.getSource().sendSuccess(() -> Component.literal("§b[DevLoop] " + st), false);
                    return 1;
                })));
    }

    @SuppressWarnings("unchecked")
    public static String describe(Map<String, Object> r) {
        if (Boolean.FALSE.equals(r.get("ok")) && r.containsKey("error")) return "§c[DevLoop] 重载失败: " + r.get("error");
        StringBuilder sb = new StringBuilder();
        Object c = r.get("classes");
        int redefined = 0;
        List<Object> failed = List.of();
        if (c instanceof Map<?, ?> cm) {
            if (cm.get("redefined") instanceof List<?> l) redefined = l.size();
            if (cm.get("failed") instanceof List<?> l) failed = (List<Object>) l;
        }
        sb.append(failed.isEmpty() ? "§a" : "§6").append("[DevLoop] 重载完成：替换 ").append(redefined).append(" 个类");
        Object res = r.get("changedResources");
        if (res instanceof List<?> l && !l.isEmpty()) sb.append("，资源变化 ").append(l.size()).append(" 个");
        sb.append("，耗时 ").append(r.get("millis")).append("ms");
        for (Object f : failed) {
            if (f instanceof Map<?, ?> fm) sb.append("\n§c  ✗ ").append(fm.get("class")).append(": ").append(fm.get("reason"));
        }
        if (Boolean.TRUE.equals(r.get("needsRestart"))) sb.append("\n§c  部分修改需要重启游戏才能生效");
        return sb.toString();
    }
}
