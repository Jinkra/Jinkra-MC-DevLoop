package dev.mcdevloop.fabric;

import dev.mcdevloop.common.DevLoopClientCommon;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;

/** Fabric 客户端入口：把客户端事件转发给公共适配逻辑。 */
public final class DevLoopFabricClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        DevLoopClientCommon.init();
        ClientLifecycleEvents.CLIENT_STARTED.register(DevLoopClientCommon::onClientStarted);
        ClientTickEvents.END_CLIENT_TICK.register(DevLoopClientCommon::onClientTick);
        ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> DevLoopClientCommon.onScreenInit(mc, screen));
        ClientPlayConnectionEvents.JOIN.register((h, sender, mc) -> DevLoopClientCommon.onJoinWorld(mc));
        ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> DevLoopClientCommon.onLeaveWorld());
    }
}
