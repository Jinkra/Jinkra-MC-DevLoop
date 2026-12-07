package dev.mcdevloop.neoforge;

import dev.mcdevloop.common.DevLoopClientCommon;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

/** NeoForge 客户端事件（单独成类，避免专用服务器加载客户端类）。 */
final class DevLoopNeoForgeClient {
    private static boolean started;

    private DevLoopNeoForgeClient() {}

    static void init() {
        DevLoopClientCommon.init();
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, e -> {
            Minecraft mc = Minecraft.getInstance();
            if (!started) {
                started = true;
                DevLoopClientCommon.onClientStarted(mc);
            }
            DevLoopClientCommon.onClientTick(mc);
        });
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class,
                e -> DevLoopClientCommon.onScreenInit(Minecraft.getInstance(), e.getScreen()));
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class,
                e -> DevLoopClientCommon.onJoinWorld(Minecraft.getInstance()));
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class,
                e -> DevLoopClientCommon.onLeaveWorld());
    }
}
