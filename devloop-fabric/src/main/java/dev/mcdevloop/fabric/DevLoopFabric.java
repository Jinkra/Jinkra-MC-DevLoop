package dev.mcdevloop.fabric;

import dev.mcdevloop.common.AgentBridge;
import dev.mcdevloop.common.DevLoopCommon;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Fabric 入口：把 Fabric 事件转发给公共适配逻辑。 */
public final class DevLoopFabric implements ModInitializer {
    @Override
    public void onInitialize() {
        FabricLoader fl = FabricLoader.getInstance();
        DevLoopCommon.init(() -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("loader", "fabric");
            m.put("loaderVersion", fl.getModContainer("fabricloader")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?"));
            m.put("mods", fl.getAllMods().size());
            return m;
        }, fl.getEnvironmentType() == EnvType.CLIENT);
        AgentBridge.register("adapter.transformClass", DevLoopFabric::transformClass);

        ServerLifecycleEvents.SERVER_STARTED.register(DevLoopCommon::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> DevLoopCommon.onServerStopping());
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((s, rm, ok) -> DevLoopCommon.onDataReloaded(ok));
        ServerPlayConnectionEvents.JOIN.register((h, sender, s) ->
                DevLoopCommon.onPlayerJoined(h.player.getGameProfile().getName()));
        CommandRegistrationCallback.EVENT.register((d, reg, env) -> DevLoopCommon.registerCommands(d));
    }

    private static Method fabricTransform;
    private static boolean fabricTransformResolved;

    /** 让热替换的字节码经过与 Knot 相同的 Fabric 预处理（环境裁剪等）。 */
    static Map<String, Object> transformClass(Map<String, Object> a) {
        Map<String, Object> r = new HashMap<>();
        byte[] bytes = (byte[]) a.get("bytes");
        r.put("bytes", bytes);
        try {
            synchronized (DevLoopFabric.class) {
                if (!fabricTransformResolved) {
                    fabricTransformResolved = true;
                    Class<?> c = Class.forName("net.fabricmc.loader.impl.transformer.FabricTransformer");
                    fabricTransform = c.getMethod("transform", boolean.class, EnvType.class, String.class, byte[].class);
                }
            }
            if (fabricTransform != null) {
                Object out = fabricTransform.invoke(null, FabricLoader.getInstance().isDevelopmentEnvironment(),
                        FabricLoader.getInstance().getEnvironmentType(), a.get("name"), bytes);
                if (out instanceof byte[] b) r.put("bytes", b);
            }
        } catch (Throwable ignored) {
            // Loader 内部 API 变化时退回原始字节码
        }
        return r;
    }
}
