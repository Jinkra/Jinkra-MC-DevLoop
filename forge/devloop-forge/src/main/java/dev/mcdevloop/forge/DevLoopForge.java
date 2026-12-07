package dev.mcdevloop.forge;

import dev.mcdevloop.common.DevLoopCommon;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.OnDatapackSyncEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

/** Forge 入口：把 Forge 事件转发给公共适配逻辑。 */
@Mod("devloop")
public final class DevLoopForge {
    public DevLoopForge() {
        boolean client = FMLEnvironment.dist.isClient();
        DevLoopCommon.init(() -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("loader", "forge");
            m.put("loaderVersion", ModList.get().getModContainerById("forge")
                    .map(c -> c.getModInfo().getVersion().toString()).orElse("?"));
            m.put("mods", ModList.get().size());
            return m;
        }, client);

        var bus = MinecraftForge.EVENT_BUS;
        bus.addListener(EventPriority.NORMAL, false, ServerStartedEvent.class, e -> DevLoopCommon.onServerStarted(e.getServer()));
        bus.addListener(EventPriority.NORMAL, false, ServerStoppingEvent.class, e -> DevLoopCommon.onServerStopping());
        bus.addListener(EventPriority.NORMAL, false, RegisterCommandsEvent.class, e -> DevLoopCommon.registerCommands(e.getDispatcher()));
        bus.addListener(EventPriority.NORMAL, false, PlayerEvent.PlayerLoggedInEvent.class,
                e -> DevLoopCommon.onPlayerJoined(e.getEntity().getGameProfile().getName()));
        bus.addListener(EventPriority.NORMAL, false, OnDatapackSyncEvent.class, e -> {
            if (e.getPlayer() == null) DevLoopCommon.onDataReloaded(true);
        });
        if (client) DevLoopForgeClient.init();
    }
}
