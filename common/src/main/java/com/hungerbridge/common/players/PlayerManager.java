package com.hungerbridge.common.players;

import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.ServerTask;
import com.hungerbridge.common.ServerTimeoutException;

import java.util.List;
import java.util.concurrent.ExecutionException;

/**
 * Player management of one platform. Changes are idempotent: what is already so is not an
 * error but {@link Change#changed} false.
 */
public interface PlayerManager {

    /** The {@code source} of a ban made through the API. */
    String BAN_SOURCE = "HungerBridge";

    /** @param expires of a ban: epoch seconds, 0 = never */
    record Change(PlayerId player, boolean changed, long expires) {
        public Change(PlayerId player, boolean changed) {
            this(player, changed, 0L);
        }
    }

    record Whitelist(boolean enabled, List<PlayerId> players) {}

    PlayerInfo info(PlayerQuery player) throws PlayerException, ServerTimeoutException;

    /** @param reason shown to the player; {@code null} for Minecraft's own text */
    Change kick(PlayerQuery player, String reason) throws PlayerException, ServerTimeoutException;

    /**
     * Bans and disconnects the player. An existing ban stays as it is.
     *
     * @param reason  {@code null} for Minecraft's default
     * @param expires epoch seconds, 0 = never
     */
    Change ban(PlayerQuery player, String reason, long expires) throws PlayerException, ServerTimeoutException;

    Change pardon(PlayerQuery player) throws PlayerException, ServerTimeoutException;

    Whitelist whitelist() throws ServerTimeoutException;

    /** Adds or removes a player. Where the whitelist is enforced, removed players are disconnected. */
    Change whitelist(PlayerQuery player, boolean listed) throws PlayerException, ServerTimeoutException;

    /** Turns the whitelist on or off; returns whether that changed anything. */
    boolean enableWhitelist(boolean enabled) throws ServerTimeoutException;

    /** Sends plain text to one online player. */
    Change message(PlayerQuery player, String text) throws PlayerException, ServerTimeoutException;

    /** Waits for {@code task} and unwraps what it threw. */
    static <T> T await(ServerTask<T> task) throws PlayerException, ServerTimeoutException {
        try {
            return task.await(CommandExecutor.COMMAND_TIMEOUT_MS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof PlayerException p) throw p;
            throw new IllegalStateException("Player management failed", e.getCause());
        }
    }
}
