package dev.chatlogger;

import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.network.chat.Component;

public class ChatLoggerMod implements ClientModInitializer {
    private static final int AUTOSAVE_TICKS = 20 * 30;
    private int tickCounter = 0;

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> register(dispatcher));

        // Signed player chat: sender name comes from the chat type's bound name.
        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) ->
                ChatLogger.record(params.name().getString(), message.getString(), "CHAT", receptionTimestamp));

        // System / game messages (what most servers like DonutSMP use for chat). Action bar is ignored.
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) {
                ChatLogger.record(null, message.getString(), "GAME", null);
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (++tickCounter >= AUTOSAVE_TICKS) {
                tickCounter = 0;
                ChatLogger.autosave();
            }
        });

        // Leaving the server ends the session and saves it.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> ChatLogger.stopAndSave());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> ChatLogger.stopAndSave());
    }

    private static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(ClientCommandManager.literal("chatlog")
                .then(ClientCommandManager.literal("start").executes(ctx -> {
                    reply(ctx.getSource(), ChatLogger.start());
                    return 1;
                }))
                .then(ClientCommandManager.literal("stop").executes(ctx -> {
                    reply(ctx.getSource(), ChatLogger.stop());
                    return 1;
                }))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    reply(ctx.getSource(), ChatLogger.status());
                    return 1;
                })));
    }

    private static void reply(FabricClientCommandSource source, String text) {
        source.sendFeedback(Component.literal("[ChatLogger] " + text));
    }
}
