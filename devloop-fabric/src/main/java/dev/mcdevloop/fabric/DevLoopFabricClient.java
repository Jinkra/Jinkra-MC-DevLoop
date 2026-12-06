package dev.mcdevloop.fabric;

import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.flag.FeatureFlags;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class DevLoopFabricClient implements ClientModInitializer {
    private static boolean autoWorldDone;
    /** 后台启动模式下，用户点击过游戏窗口后才允许锁定鼠标。 */
    public static volatile boolean userEngaged;

    @Override
    public void onInitializeClient() {
        AgentBridge.register("adapter.reloadResources", a -> reloadResources());
        AgentBridge.register("adapter.screenshot", a -> screenshot());
        AgentBridge.register("adapter.stop", a -> {
            Minecraft mc = Minecraft.getInstance();
            mc.execute(mc::stop);
            return Results.ok();
        });
        DevLoopFabric.clientStatus = DevLoopFabricClient::clientStatus;

        ClientLifecycleEvents.CLIENT_STARTED.register(mc -> {
            // 开发运行时窗口常在后台，关闭“失焦暂停”，否则单人世界会停止运转，自动化测试会卡住
            if (AgentBridge.available()) mc.options.pauseOnLostFocus = false;
            // 原版的“窗口激活”标记默认为 true，只在焦点变化时更新；后台启动时按真实焦点初始化
            if (Boolean.getBoolean("devloop.background")) mc.setWindowActive(realFocus(mc));
            AgentBridge.emit("client.started", null);
        });
        // 窗口在后台时进入存档仍会弹出暂停菜单，单人世界随之停止 tick；开发时自动关掉它
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (AgentBridge.available() && mc.screen instanceof PauseScreen && !mc.isWindowActive()
                    && mc.hasSingleplayerServer()) {
                mc.setScreen(null);
            }
        });
        ClientPlayConnectionEvents.JOIN.register((h, sender, mc) ->
                AgentBridge.emit("world.joined", Map.of("singleplayer", mc.isLocalServer())));
        ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> AgentBridge.emit("world.left", null));

        // -Ddevloop.autoWorld=<存档名>：启动后自动进入（不存在则创建超平坦创造测试世界）
        String autoWorld = System.getProperty("devloop.autoWorld");
        if (autoWorld != null && !autoWorld.isBlank()) {
            ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> {
                if (!autoWorldDone && screen instanceof TitleScreen) {
                    autoWorldDone = true;
                    mc.execute(() -> openOrCreateWorld(mc, autoWorld.trim(), screen));
                }
            });
        }
    }

    private static Map<String, Object> clientStatus() {
        Minecraft mc = Minecraft.getInstance();
        Map<String, Object> m = new LinkedHashMap<>();
        Screen sc = mc.screen;
        m.put("screen", sc == null ? null : sc.getClass().getSimpleName());
        m.put("fps", mc.getFps());
        m.put("inWorld", mc.level != null);
        m.put("paused", mc.isPaused());
        m.put("focused", realFocus(mc));
        m.put("background", Boolean.getBoolean("devloop.background"));
        if (mc.player != null) {
            m.put("player", mc.player.getGameProfile().getName());
            m.put("pos", String.format("%.1f %.1f %.1f", mc.player.getX(), mc.player.getY(), mc.player.getZ()));
            m.put("dimension", mc.player.level().dimension().location().toString());
        }
        return m;
    }

    private static boolean realFocus(Minecraft mc) {
        try {
            return GLFW.glfwGetWindowAttrib(mc.getWindow().getWindow(), GLFW.GLFW_FOCUSED) == GLFW.GLFW_TRUE;
        } catch (Throwable t) {
            return mc.isWindowActive();
        }
    }

    /** 等价于 F3+T，等待资源重载完成。 */
    private static Map<String, Object> reloadResources() {
        Minecraft mc = Minecraft.getInstance();
        long t0 = System.nanoTime();
        try {
            CompletableFuture<Void> f = mc.submit((Supplier<CompletableFuture<Void>>) mc::reloadResourcePacks)
                    .thenCompose(x -> x);
            f.get(180, TimeUnit.SECONDS);
        } catch (Throwable t) {
            return Results.error(t);
        }
        Map<String, Object> r = Results.ok();
        r.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return r;
    }

    private static Map<String, Object> screenshot() {
        Minecraft mc = Minecraft.getInstance();
        try {
            Path dir = mc.gameDirectory.toPath().resolve("screenshots");
            Files.createDirectories(dir);
            Path file = dir.resolve("devloop-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".png");
            mc.submit(() -> {
                try (NativeImage img = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
                    img.writeToFile(file);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).get(30, TimeUnit.SECONDS);
            Map<String, Object> r = Results.ok();
            r.put("path", file.toAbsolutePath().toString());
            return r;
        } catch (Throwable t) {
            return Results.error(t);
        }
    }

    private static void openOrCreateWorld(Minecraft mc, String name, Screen parent) {
        try {
            if (mc.getLevelSource().levelExists(name)) {
                DevLoopFabric.LOG.info("[DevLoop] 自动进入存档 {}", name);
                mc.createWorldOpenFlows().openWorld(name, () -> mc.setScreen(new TitleScreen()));
                return;
            }
            DevLoopFabric.LOG.info("[DevLoop] 创建测试存档 {}（超平坦/创造/和平/永昼）", name);
            GameRules rules = new GameRules();
            rules.getRule(GameRules.RULE_DAYLIGHT).set(false, null);
            rules.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, null);
            rules.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, null);
            LevelSettings settings = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, rules,
                    new WorldDataConfiguration(DataPackConfig.DEFAULT, FeatureFlags.DEFAULT_FLAGS));
            WorldOptions options = new WorldOptions(0L, false, false);
            mc.createWorldOpenFlows().createFreshLevel(name, settings, options,
                    registries -> registries.lookupOrThrow(Registries.WORLD_PRESET)
                            .getOrThrow(WorldPresets.FLAT).value().createWorldDimensions(),
                    parent);
        } catch (Throwable t) {
            DevLoopFabric.LOG.error("[DevLoop] 自动进入存档失败", t);
        }
    }
}
