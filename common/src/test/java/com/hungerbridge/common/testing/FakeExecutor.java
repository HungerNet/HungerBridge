package com.hungerbridge.common.testing;

import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.common.players.PlayerQuery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Deterministic stand-in for a Minecraft server, used by tests and the standalone bridge.
 * Like the real platforms, feedback reaches the console ({@code console}) only when
 * {@code showConsole} is true.
 */
public class FakeExecutor implements CommandExecutor {

    /** Command text that simulates a server thread that does not answer in time. */
    public static final String TIMEOUT_COMMAND = "hb-test-timeout";

    public final List<String> executed = new CopyOnWriteArrayList<>();
    public final List<Boolean> showConsoleFlags = new CopyOnWriteArrayList<>();
    /** Names of the online players; {@code null}, like the values below, for "the server did not answer". */
    public volatile List<String> players = new ArrayList<>();
    public volatile Performance performance = new Performance(20.0, 19.9, 19.8, 19.7, 1.25);
    public volatile Map<String, Integer> chunks = worlds(441);
    public volatile Map<String, Integer> entities = worlds(12);
    public volatile String weather = "clear";
    /** What {@link #run} throws, if anything. */
    public volatile Throwable failure;
    public final FakePlayers playerManager = new FakePlayers();
    private final Consumer<String> console;
    private final long startedAt = System.currentTimeMillis();

    public FakeExecutor() {
        this(line -> {});
    }

    /** @param console receives feedback lines echoed to the console */
    public FakeExecutor(Consumer<String> console) {
        this.console = console;
    }

    private static Map<String, Integer> worlds(int overworld) {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("world", overworld);
        m.put("world_nether", 0);
        m.put("world_the_end", 0);
        return m;
    }

    @Override
    public List<String> run(String command, boolean showConsole) throws ServerTimeoutException {
        executed.add(command);
        showConsoleFlags.add(showConsole);
        String cmd = command.startsWith("/") ? command.substring(1) : command;
        if (failure instanceof Error e) throw e;
        if (failure instanceof RuntimeException e) throw e;
        if (cmd.equals(TIMEOUT_COMMAND)) throw new ServerTimeoutException(COMMAND_TIMEOUT_MS, false);
        List<String> feedback;
        if (cmd.equals("list")) {
            feedback = List.of("There are " + players.size() + " of a max of 20 players online: " + String.join(", ", players));
        } else if (cmd.equals("seed")) {
            feedback = List.of("Seed: [1234567890]");
        } else if (cmd.startsWith("say ")) {
            feedback = List.of("[Server] " + cmd.substring(4));
        } else {
            feedback = List.of("Unknown or incomplete command: " + cmd);
        }
        if (showConsole) feedback.forEach(console);
        return feedback;
    }

    @Override public Performance performance() { return performance; }
    @Override
    public List<PlayerId> onlinePlayers() {
        return players == null ? null : players.stream().map(name -> new PlayerId(name, PlayerQuery.offlineUuid(name))).toList();
    }

    @Override public int maxPlayers() { return 20; }

    @Override public Map<String, Integer> chunkCounts() { return chunks; }
    @Override public Map<String, Integer> entityCounts() { return entities; }
    @Override public PlayerManager players() { return playerManager; }

    @Override
    public long worldFullTime() {
        // 20 ticks per second since start, starting at "day 1, 1000"
        return 24000L + 1000L + (System.currentTimeMillis() - startedAt) / 50L;
    }

    @Override
    public String weather() {
        return weather;
    }
}
