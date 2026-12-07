package dev.mcdevloop.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/** Paper 插件适配层：命令执行、数据包重载、状态与 /dev 命令。类热替换由探针完成。 */
public final class DevLoopPaper extends JavaPlugin implements Listener {
    private volatile boolean loaded;

    @Override
    public void onEnable() {
        if (!AgentBridge.available()) {
            getLogger().warning("[DevLoop] 未检测到探针 (-javaagent:devloop-agent.jar)，热重载与远程控制不可用");
        }
        AgentBridge.register("adapter.info", a -> info());
        AgentBridge.register("adapter.status", a -> status());
        AgentBridge.register("adapter.command", this::command);
        AgentBridge.register("adapter.reloadData", a -> sync("数据包重载", () -> {
            long t0 = System.nanoTime();
            Bukkit.reloadData();
            Map<String, Object> r = ok();
            r.put("millis", (System.nanoTime() - t0) / 1_000_000);
            return r;
        }));
        AgentBridge.register("adapter.stop", a -> {
            Bukkit.getScheduler().runTask(this, Bukkit::shutdown);
            return ok();
        });
        getServer().getPluginManager().registerEvents(this, this);
        AgentBridge.emit("adapter.ready", info());
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent e) {
        loaded = true;
        AgentBridge.emit("server.started", Map.of("dedicated", true));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        AgentBridge.emit("player.joined", Map.of("name", e.getPlayer().getName()));
    }

    private Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("loader", "paper");
        m.put("loaderVersion", Bukkit.getVersion());
        m.put("mcVersion", Bukkit.getMinecraftVersion());
        m.put("side", "server");
        m.put("plugins", Bukkit.getPluginManager().getPlugins().length);
        return m;
    }

    private Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", loaded ? "running" : "starting");
        if (loaded) {
            m.put("tps", Math.round(Math.min(20.0, Bukkit.getTPS()[0]) * 100) / 100.0);
            m.put("mspt", Math.round(Bukkit.getAverageTickTime() * 100) / 100.0);
            m.put("tick", Bukkit.getCurrentTick());
            List<String> players = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) players.add(p.getName());
            m.put("players", players);
            List<World> worlds = Bukkit.getWorlds();
            m.put("world", worlds.isEmpty() ? null : worlds.get(0).getName());
        }
        return m;
    }

    /** 以控制台身份执行命令，收集反馈文本。 */
    private Map<String, Object> command(Map<String, Object> a) {
        String cmd = String.valueOf(a.getOrDefault("command", "")).trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        if (cmd.isEmpty()) return error("命令为空");
        long waitMs = a.get("waitMs") instanceof Number n ? n.longValue() : 0;
        List<String> output = Collections.synchronizedList(new ArrayList<>());
        final String finalCmd = cmd;
        Map<String, Object> r = sync("执行命令", () -> {
            CommandSender sender = Bukkit.createCommandSender(
                    c -> output.add(PlainTextComponentSerializer.plainText().serialize(c)));
            boolean success = Bukkit.dispatchCommand(sender, finalCmd);
            Map<String, Object> m = ok();
            m.put("success", success);
            m.put("result", success ? 1 : 0);
            return m;
        });
        if (Boolean.TRUE.equals(r.get("ok"))) {
            if (waitMs > 0) {
                try { Thread.sleep(Math.min(waitMs, 120_000)); } catch (InterruptedException ignored) {}
            }
            synchronized (output) { r.put("output", new ArrayList<>(output)); }
        }
        return r;
    }

    private Map<String, Object> sync(String what, Callable<Map<String, Object>> task) {
        try {
            if (Bukkit.isPrimaryThread()) return task.call();
            return Bukkit.getScheduler().callSyncMethod(this, task).get(60, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            return error(what + "失败: " + c);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0] : "status";
        if (sub.equalsIgnoreCase("reload")) {
            if (!AgentBridge.available()) {
                sender.sendMessage(Component.text("DevLoop 探针未挂载", NamedTextColor.RED));
                return true;
            }
            sender.sendMessage(Component.text("[DevLoop] 正在重载…", NamedTextColor.YELLOW));
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                Map<String, Object> r;
                try { r = AgentBridge.call("core.reload", new HashMap<>()); }
                catch (Throwable e) { r = error(e.toString()); }
                Map<String, Object> rr = r;
                Bukkit.getScheduler().runTask(this, () -> sender.sendMessage(describe(rr)));
            });
        } else {
            sender.sendMessage(Component.text("[DevLoop] " + status(), NamedTextColor.AQUA));
        }
        return true;
    }

    private static Component describe(Map<String, Object> r) {
        if (Boolean.FALSE.equals(r.get("ok")) && r.containsKey("error")) {
            return Component.text("[DevLoop] 重载失败: " + r.get("error"), NamedTextColor.RED);
        }
        int redefined = 0;
        List<?> failed = List.of();
        if (r.get("classes") instanceof Map<?, ?> c) {
            if (c.get("redefined") instanceof List<?> l) redefined = l.size();
            if (c.get("failed") instanceof List<?> l) failed = l;
        }
        StringBuilder sb = new StringBuilder("[DevLoop] 重载完成：替换 " + redefined + " 个类，耗时 " + r.get("millis") + "ms");
        for (Object f : failed) if (f instanceof Map<?, ?> fm) sb.append("\n  ✗ ").append(fm.get("class")).append(": ").append(fm.get("reason"));
        if (Boolean.TRUE.equals(r.get("needsRestart"))) sb.append("\n  部分修改需要重启服务器才能生效");
        return Component.text(sb.toString(), failed.isEmpty() ? NamedTextColor.GREEN : NamedTextColor.GOLD);
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    private static Map<String, Object> error(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }
}
