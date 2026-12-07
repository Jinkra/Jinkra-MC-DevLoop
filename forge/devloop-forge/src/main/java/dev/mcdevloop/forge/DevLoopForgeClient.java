package dev.mcdevloop.forge;

import dev.mcdevloop.common.DevLoopClientCommon;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;

/** Forge 客户端事件（单独成类，避免专用服务器加载客户端类）。 */
final class DevLoopForgeClient {
    private static boolean started;

    private DevLoopForgeClient() {}

    static void init() {
        DevLoopClientCommon.init();
        var bus = MinecraftForge.EVENT_BUS;
        bus.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent.class, e -> {
            if (e.phase != TickEvent.Phase.END) return;
            Minecraft mc = Minecraft.getInstance();
            if (!started) {
                started = true;
                DevLoopClientCommon.onClientStarted(mc);
            }
            DevLoopClientCommon.onClientTick(mc);
        });
        bus.addListener(EventPriority.NORMAL, false, ScreenEvent.Init.Post.class,
                e -> DevLoopClientCommon.onScreenInit(Minecraft.getInstance(), e.getScreen()));
        bus.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.LoggingIn.class,
                e -> DevLoopClientCommon.onJoinWorld(Minecraft.getInstance()));
        bus.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.LoggingOut.class,
                e -> DevLoopClientCommon.onLeaveWorld());
    }
}
