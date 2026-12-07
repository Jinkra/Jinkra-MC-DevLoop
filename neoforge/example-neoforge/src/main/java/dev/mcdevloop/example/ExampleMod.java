package dev.mcdevloop.example;

import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

@Mod("example")
public final class ExampleMod {
    public ExampleMod() {
        NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, e ->
                e.getDispatcher().register(Commands.literal("example").executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Component.literal(Greeting.message()), false);
                    return Greeting.number();
                })));
    }
}
