package com.hungerbridge.common;

import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerManager;

import java.util.List;
import java.util.Map;

/**
 * What a platform (Paper/Folia, Fabric, NeoForge) provides to the HTTP API: command execution,
 * read-only game metrics and player management. All game state is accessed on the thread that
 * owns it, with a timeout, so a stalled server never hangs an HTTP request. A metric that a
 * stalled server didn't answer is reported as unavailable, never as a value that looks fine.
 */
public interface CommandExecutor {

    /** Upper bound for running one command, or one change to a player, on the server thread. */
    long COMMAND_TIMEOUT_MS = 5_000L;
    /** Upper bound for reading a metric on the server thread. */
    long METRIC_TIMEOUT_MS = 2_000L;

    /**
     * Ticks per second (recently, and over 1, 5 and 15 minutes) and milliseconds per tick; -1
     * where unavailable.
     */
    record Performance(double tps, double tps1m, double tps5m, double tps15m, double mspt) {
        public static final Performance UNAVAILABLE = new Performance(-1.0, -1.0, -1.0, -1.0, -1.0);
    }

    /**
     * Runs {@code command} with full (console-level) permissions and returns its feedback.
     *
     * <p>Feedback is captured from a dedicated command source, not from the console log.
     * With {@code showConsole == false} nothing of the feedback is written to the server
     * console; with {@code true} each feedback line is also sent to the console exactly as
     * the console's own commands are. Game side effects that the server logs by itself (for
     * example the chat broadcast of {@code /say}) are not command feedback.
     *
     * @return feedback lines in order (possibly empty), as plain text
     * @throws ServerTimeoutException the server thread did not finish the command within
     *                                {@link #COMMAND_TIMEOUT_MS}
     */
    List<String> run(String command, boolean showConsole) throws ServerTimeoutException;

    /** All values from the same moment. */
    Performance performance();

    /** {@code null} if unavailable. */
    List<PlayerId> onlinePlayers();

    int maxPlayers();

    /**
     * Loaded chunks by protocol world key: {@code world}, {@code world_nether},
     * {@code world_the_end}, and other worlds under their own name. -1 for a world that could
     * not be sampled; {@code null} if none could.
     */
    Map<String, Integer> chunkCounts();

    /** Like {@link #chunkCounts}. */
    Map<String, Integer> entityCounts();

    /**
     * Absolute overworld day-time in ticks ({@code /time query daytime} without the modulo),
     * or -1 if unavailable.
     */
    long worldFullTime();

    /** {@code clear}, {@code rain} or {@code thunder}; {@code null} if unavailable. */
    String weather();

    PlayerManager players();
}
