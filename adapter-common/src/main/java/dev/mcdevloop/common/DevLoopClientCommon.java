package dev.mcdevloop.common;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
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

/**
 * 与加载器无关的客户端适配逻辑。各加载器把客户端事件转发到 on* 方法，并在客户端初始化时调用 {@link #init}。
 */
public final class DevLoopClientCommon {
    private static boolean autoWorldDone;
    /** 后台启动模式下，用户点击过游戏窗口后才允许锁定鼠标。 */
    public static volatile boolean userEngaged;

    private DevLoopClientCommon() {}

    public static void init() {
        AgentBridge.register("adapter.reloadResources", a -> reloadResources());
        AgentBridge.register("adapter.screenshot", a -> screenshot());
        AgentBridge.register("adapter.stop", a -> {
            Minecraft mc = Minecraft.getInstance();
            mc.execute(mc::stop);
            return Results.ok();
        });
        DevLoopCommon.clientStatus = DevLoopClientCommon::clientStatus;
    }

    public static void onClientStarted(Minecraft mc) {
        // 开发运行时窗口常在后台，关闭“失焦暂停”，否则单人世界会停止运转，自动化测试会卡住
        if (AgentBridge.available()) mc.options.pauseOnLostFocus = false;
        // 原版的“窗口激活”标记默认为 true，只在焦点变化时更新；后台启动时按真实焦点初始化
        if (Boolean.getBoolean("devloop.background")) mc.setWindowActive(realFocus(mc));
        AgentBridge.emit("client.started", null);
    }

    /** 窗口在后台时进入存档仍会弹出暂停菜单，单人世界随之停止 tick；开发时自动关掉它。 */
    public static void onClientTick(Minecraft mc) {
        if (AgentBridge.available() && mc.screen instanceof PauseScreen && !mc.isWindowActive()
                && mc.hasSingleplayerServer()) {
            mc.setScreen(null);
        }
    }

    /** -Ddevloop.autoWorld=<存档名>：启动后自动进入（不存在则创建超平坦创造测试世界）。 */
    public static void onScreenInit(Minecraft mc, Screen screen) {
        // 全新的运行目录会先停在无障碍欢迎页，进不了标题画面
        if (AgentBridge.available() && screen instanceof AccessibilityOnboardingScreen) {
            mc.execute(() -> {
                mc.options.onboardingAccessibilityFinished();
                mc.setScreen(new TitleScreen());
            });
            return;
        }
        String autoWorld = System.getProperty("devloop.autoWorld");
        if (autoWorld == null || autoWorld.isBlank()) return;
        if (!autoWorldDone && screen instanceof TitleScreen) {
            autoWorldDone = true;
            mc.execute(() -> openOrCreateWorld(mc, autoWorld.trim(), screen));
        }
    }

    public static void onJoinWorld(Minecraft mc) {
        AgentBridge.emit("world.joined", Map.of("singleplayer", mc.isLocalServer()));
    }

    public static void onLeaveWorld() {
        AgentBridge.emit("world.left", null);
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
                DevLoopCommon.LOG.info("[DevLoop] 自动进入存档 {}", name);
                mc.createWorldOpenFlows().openWorld(name, () -> mc.setScreen(new TitleScreen()));
                return;
            }
            DevLoopCommon.LOG.info("[DevLoop] 创建测试存档 {}（超平坦/创造/和平/永昼）", name);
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
            DevLoopCommon.LOG.error("[DevLoop] 自动进入存档失败", t);
        }
    }
}
