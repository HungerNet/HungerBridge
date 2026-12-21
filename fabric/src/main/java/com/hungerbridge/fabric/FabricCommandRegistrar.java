package com.hungerbridge.fabric;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommonCommandHandler;
import com.hungerbridge.common.message.BridgeMessage;
import com.hungerbridge.fabric.mixin.CommandSourceStackAccessor;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.rcon.RconConsoleSource;

import java.util.function.Supplier;

/**
 * Brigadier tree for {@code /hungerbridge} and {@code /hb}. Console only, like the Paper
 * command: token pickups print a secret, and minting tokens must not be open to players,
 * command blocks or functions. Two layers, as on Paper (permission, then sender check):
 * <ul>
 *   <li>the node requires owner permissions, so it is absent from the command tree of
 *       non-operators and unusable by command blocks and functions (level 2 by default);</li>
 *   <li>execution then requires the server console or RCON ({@link #isServerConsole}), so an
 *       operator player is refused too.</li>
 * </ul>
 * The node requirement must be a vanilla {@code PermissionProviderCheck}: from 26.4 Minecraft
 * rejects any other predicate while building the command tree. All logic lives in
 * {@link CommonCommandHandler}.
 */
public final class FabricCommandRegistrar {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, BridgeServer bridgeServer, String name) {
        register(dispatcher, () -> bridgeServer, name);
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, Supplier<BridgeServer> bridgeServer, String name) {
        var cmd = Commands.literal(name)
                .requires(Commands.<CommandSourceStack>hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_OWNER)));
        cmd.executes(ctx -> run(name, bridgeServer, ctx.getSource()));
        cmd.then(Commands.literal("help").executes(ctx -> run(name, bridgeServer, ctx.getSource(), "help")));
        cmd.then(Commands.literal("reload").executes(ctx -> run(name, bridgeServer, ctx.getSource(), "reload")));

        var token = Commands.literal("token").executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token"));
        token.then(Commands.literal("list").executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", "list")));

        // token create <id> <policy> [expirySeconds]
        var create = Commands.literal("create")
                .executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", "create"));
        var createId = Commands.argument("id", FabricCompat.wordArgument());
        var createPolicy = Commands.argument("policy", FabricCompat.wordArgument())
                .executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", "create",
                        FabricCompat.getWord(ctx, "id"), FabricCompat.getWord(ctx, "policy")));
        createPolicy.then(Commands.argument("expiry", FabricCompat.longArgument())
                .executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", "create",
                        FabricCompat.getWord(ctx, "id"), FabricCompat.getWord(ctx, "policy"),
                        Long.toString(FabricCompat.getLong(ctx, "expiry")))));
        createId.then(createPolicy);
        create.then(createId);
        token.then(create);

        for (String sub : new String[] {"rotate", "revoke", "remove"}) {
            token.then(Commands.literal(sub)
                    .executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", sub))
                    .then(Commands.argument("id", FabricCompat.wordArgument())
                            .executes(ctx -> run(name, bridgeServer, ctx.getSource(), "token", sub, FabricCompat.getWord(ctx, "id")))));
        }
        cmd.then(token);
        dispatcher.register(cmd);
    }

    /**
     * The server console or RCON, with owner permissions. Not a player or other entity, not a
     * command block (which has no entity either, so {@code getEntity() == null} is not enough)
     * and not a function: tick/load and scheduled functions run as the server itself, but with
     * the {@code function-permission-level} (2 by default), not owner permissions.
     */
    static boolean isServerConsole(CommandSourceStack source) {
        CommandSource origin = ((CommandSourceStackAccessor) source).hungerbridge$source();
        return (origin instanceof MinecraftServer || origin instanceof RconConsoleSource)
                && source.permissions().hasPermission(Permissions.COMMANDS_OWNER);
    }

    private static int run(String name, Supplier<BridgeServer> bridgeServer, CommandSourceStack source, String... args) {
        if (!isServerConsole(source)) {
            source.sendFailure(FabricMessages.render(BridgeMessage.error("/" + name + " can only be used from the server console")));
            return 0;
        }
        for (BridgeMessage message : CommonCommandHandler.handle(bridgeServer.get(), args)) {
            source.sendSuccess(() -> FabricMessages.render(message), false);
        }
        return 1;
    }
    private FabricCommandRegistrar() {}
}
