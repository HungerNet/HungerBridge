package com.hungerbridge.fabric;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommonCommandHandler;
import com.hungerbridge.common.message.BridgeMessage;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.function.Supplier;

/**
 * Brigadier tree for {@code /hungerbridge} and {@code /hb}. Console only (sources without
 * an entity), mirroring the Paper command; all logic lives in {@link CommonCommandHandler}.
 */
public final class FabricCommandRegistrar {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, BridgeServer bridgeServer, String name) {
        register(dispatcher, () -> bridgeServer, name);
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, Supplier<BridgeServer> bridgeServer, String name) {
        var cmd = Commands.literal(name);
        cmd.executes(ctx -> run(bridgeServer, ctx.getSource()));
        cmd.then(Commands.literal("help").executes(ctx -> run(bridgeServer, ctx.getSource(), "help")));
        cmd.then(Commands.literal("reload").executes(ctx -> run(bridgeServer, ctx.getSource(), "reload")));

        var token = Commands.literal("token").executes(ctx -> run(bridgeServer, ctx.getSource(), "token"));
        token.then(Commands.literal("list").executes(ctx -> run(bridgeServer, ctx.getSource(), "token", "list")));

        // token create <id> <policy> [expirySeconds]
        var create = Commands.literal("create")
                .executes(ctx -> run(bridgeServer, ctx.getSource(), "token", "create"));
        var createId = Commands.argument("id", FabricCompat.wordArgument());
        var createPolicy = Commands.argument("policy", FabricCompat.wordArgument())
                .executes(ctx -> run(bridgeServer, ctx.getSource(), "token", "create",
                        FabricCompat.getWord(ctx, "id"), FabricCompat.getWord(ctx, "policy")));
        createPolicy.then(Commands.argument("expiry", FabricCompat.longArgument())
                .executes(ctx -> run(bridgeServer, ctx.getSource(), "token", "create",
                        FabricCompat.getWord(ctx, "id"), FabricCompat.getWord(ctx, "policy"),
                        Long.toString(FabricCompat.getLong(ctx, "expiry")))));
        createId.then(createPolicy);
        create.then(createId);
        token.then(create);

        for (String sub : new String[] {"rotate", "revoke", "remove"}) {
            token.then(Commands.literal(sub)
                    .executes(ctx -> run(bridgeServer, ctx.getSource(), "token", sub))
                    .then(Commands.argument("id", FabricCompat.wordArgument())
                            .executes(ctx -> run(bridgeServer, ctx.getSource(), "token", sub, FabricCompat.getWord(ctx, "id")))));
        }
        cmd.then(token);
        dispatcher.register(cmd);
    }

    private static int run(Supplier<BridgeServer> bridgeServer, CommandSourceStack source, String... args) {
        if (source.getEntity() != null) return 0;
        for (BridgeMessage message : CommonCommandHandler.handle(bridgeServer.get(), args)) {
            source.sendSuccess(() -> FabricMessages.render(message), false);
        }
        return 1;
    }
    private FabricCommandRegistrar() {}
}
