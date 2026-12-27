package com.hungerbridge.vanilla;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommonCommandHandler;
import com.hungerbridge.common.message.BridgeMessage;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.rcon.RconConsoleSource;

import java.util.function.Function;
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
final class VanillaCommandRegistrar {

    private final Supplier<BridgeServer> bridgeServer;
    private final Function<CommandSourceStack, CommandSource> origin;

    /**
     * @param bridgeServer the running bridge (null while the server starts or stops)
     * @param origin       who a command really comes from: the stack's {@code source} field,
     *                     private in vanilla, so each loader reads it its own way
     */
    VanillaCommandRegistrar(Supplier<BridgeServer> bridgeServer, Function<CommandSourceStack, CommandSource> origin) {
        this.bridgeServer = bridgeServer;
        this.origin = origin;
    }

    void register(CommandDispatcher<CommandSourceStack> dispatcher, String name) {
        var cmd = Commands.literal(name)
                .requires(Commands.<CommandSourceStack>hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_OWNER)));
        cmd.executes(ctx -> run(name, ctx.getSource()));
        cmd.then(Commands.literal("help").executes(ctx -> run(name, ctx.getSource(), "help")));
        cmd.then(Commands.literal("reload").executes(ctx -> run(name, ctx.getSource(), "reload")));

        var token = Commands.literal("token").executes(ctx -> run(name, ctx.getSource(), "token"));
        token.then(Commands.literal("list").executes(ctx -> run(name, ctx.getSource(), "token", "list")));

        // token create <id> <policy> [expirySeconds]
        var create = Commands.literal("create")
                .executes(ctx -> run(name, ctx.getSource(), "token", "create"));
        var createId = Commands.argument("id", CommandArguments.wordArgument());
        var createPolicy = Commands.argument("policy", CommandArguments.wordArgument())
                .executes(ctx -> run(name, ctx.getSource(), "token", "create",
                        CommandArguments.getWord(ctx, "id"), CommandArguments.getWord(ctx, "policy")));
        createPolicy.then(Commands.argument("expiry", CommandArguments.longArgument())
                .executes(ctx -> run(name, ctx.getSource(), "token", "create",
                        CommandArguments.getWord(ctx, "id"), CommandArguments.getWord(ctx, "policy"),
                        Long.toString(CommandArguments.getLong(ctx, "expiry")))));
        createId.then(createPolicy);
        create.then(createId);
        token.then(create);

        // token rotate <id> [overlapSeconds]
        token.then(Commands.literal("rotate")
                .executes(ctx -> run(name, ctx.getSource(), "token", "rotate"))
                .then(Commands.argument("id", CommandArguments.wordArgument())
                        .executes(ctx -> run(name, ctx.getSource(), "token", "rotate", CommandArguments.getWord(ctx, "id")))
                        .then(Commands.argument("overlap", CommandArguments.longArgument())
                                .executes(ctx -> run(name, ctx.getSource(), "token", "rotate", CommandArguments.getWord(ctx, "id"),
                                        Long.toString(CommandArguments.getLong(ctx, "overlap")))))));

        for (String sub : new String[] {"revoke", "remove"}) {
            token.then(Commands.literal(sub)
                    .executes(ctx -> run(name, ctx.getSource(), "token", sub))
                    .then(Commands.argument("id", CommandArguments.wordArgument())
                            .executes(ctx -> run(name, ctx.getSource(), "token", sub, CommandArguments.getWord(ctx, "id")))));
        }
        cmd.then(token);
        dispatcher.register(cmd);
    }

    /**
     * The server console or RCON, with owner permissions. Not a player or other entity, not a
     * command block (which has no entity either, so {@code getEntity() == null} is not enough)
     * and not a function: tick/load and scheduled functions run as the server itself, but with
     * the {@code function-permission-level} (2 by default), not owner permissions. In case that
     * level is 4: functions always run silently, the console never does.
     */
    private boolean isServerConsole(CommandSourceStack stack) {
        CommandSource source = origin.apply(stack);
        return (source instanceof MinecraftServer || source instanceof RconConsoleSource)
                && !stack.isSilent()
                && stack.permissions().hasPermission(Permissions.COMMANDS_OWNER);
    }

    private int run(String name, CommandSourceStack source, String... args) {
        if (!isServerConsole(source)) {
            source.sendFailure(VanillaMessages.render(BridgeMessage.error("/" + name + " can only be used from the server console")));
            return 0;
        }
        for (BridgeMessage message : CommonCommandHandler.handle(bridgeServer.get(), args)) {
            source.sendSuccess(() -> VanillaMessages.render(message), false);
        }
        return 1;
    }
}
