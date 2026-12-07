package dev.mcdevloop.neoforge;

import dev.mcdevloop.common.DevLoopCommon;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.OnDatapackSyncEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/** NeoForge 入口：把 NeoForge 事件转发给公共适配逻辑。 */
@Mod("devloop")
public final class DevLoopNeoForge {
    public DevLoopNeoForge(IEventBus modBus, ModContainer container, Dist dist) {
        DevLoopCommon.init(() -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("loader", "neoforge");
            m.put("loaderVersion", ModList.get().getModContainerById("neoforge")
                    .map(c -> c.getModInfo().getVersion().toString()).orElse("?"));
            m.put("mods", ModList.get().size());
            return m;
        }, dist.isClient());

        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> DevLoopCommon.onServerStarted(e.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, e -> DevLoopCommon.onServerStopping());
        NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, e -> DevLoopCommon.registerCommands(e.getDispatcher()));
        NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedInEvent.class,
                e -> DevLoopCommon.onPlayerJoined(e.getEntity().getGameProfile().getName()));
        NeoForge.EVENT_BUS.addListener(OnDatapackSyncEvent.class, e -> {
            if (e.getPlayer() == null) DevLoopCommon.onDataReloaded(true); // /reload 完成后会向全体同步
        });
        if (dist.isClient()) DevLoopNeoForgeClient.init();
    }
}
