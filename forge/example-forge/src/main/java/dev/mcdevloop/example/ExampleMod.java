package dev.mcdevloop.example;

import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.common.Mod;

@Mod("example")
public final class ExampleMod {
    public ExampleMod() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, RegisterCommandsEvent.class, e ->
                e.getDispatcher().register(Commands.literal("example").executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Component.literal(Greeting.message()), false);
                    return Greeting.number();
                })));
    }
}
