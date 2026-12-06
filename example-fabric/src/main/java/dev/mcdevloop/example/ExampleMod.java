package dev.mcdevloop.example;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

public final class ExampleMod implements ModInitializer {
    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) ->
                dispatcher.register(Commands.literal("example").executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Component.literal(Greeting.message()), false);
                    return Greeting.number();
                })));
    }
}
