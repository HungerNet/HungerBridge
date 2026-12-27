package com.hungerbridge.vanilla;

import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.ServerTask;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

/**
 * Fabric and NeoForge implementation. All game state is read on the server thread (the HTTP API runs
 * on its own threads), with a timeout so a stalled server cannot hang API requests.
 * Uses compiled Minecraft calls only — no reflection on mapped names, which silently
 * failed at runtime (intermediary names on 1.21.11) and reported 0/"world" for everything.
 */
public final class VanillaCommandExecutor implements CommandExecutor {

    private static final int CURRENT_SAMPLES = 100;

    private final MinecraftServer server;
    private final TickStats ticks;
    private final ToLongFunction<ServerLevel> dayTime;
    private final PlayerManager players;

    /** @param dayTime absolute day-time ticks of a level (the method differs per Minecraft version) */
    public VanillaCommandExecutor(MinecraftServer server, TickStats ticks, ToLongFunction<ServerLevel> dayTime) {
        this.server = server;
        this.ticks = ticks;
        this.dayTime = dayTime;
        this.players = new VanillaPlayers(server);
    }

    /** {@code fallback} if the server thread did not answer in time. */
    private <T> T onServerThread(Callable<T> work, T fallback) {
        return submit(work).awaitOr(fallback, METRIC_TIMEOUT_MS);
    }

    private <T> ServerTask<T> submit(Callable<T> work) {
        return submit(server, work);
    }

    /**
     * On the server thread; at once when already on it. A server that has stopped runs what it is
     * given on the calling thread, while its own thread still saves the worlds.
     */
    static <T> ServerTask<T> submit(MinecraftServer server, Callable<T> work) {
        ServerTask<T> task = new ServerTask<>(work);
        server.execute(() -> {
            if (server.isSameThread()) task.run();
            else task.refuse();
        });
        return task;
    }

    /**
     * Runs as the console (same permissions and position as {@code createCommandSourceStack()})
     * but with a {@link CapturingCommandSource}, so feedback is captured natively and only
     * echoed to the console when asked.
     */
    @Override
    public List<String> run(String command, boolean showConsole) throws ServerTimeoutException {
        CapturingCommandSource source = new CapturingCommandSource(showConsole ? server::sendSystemMessage : null);
        try {
            return submit(() -> {
                CommandSourceStack stack = server.createCommandSourceStack().withSource(source);
                server.getCommands().performPrefixedCommand(stack, command);
                return source.lines();
            }).await(COMMAND_TIMEOUT_MS);
        } catch (ExecutionException e) {
            throw new IllegalStateException("The command failed", e.getCause());
        }
    }

    /**
     * Recorded by the loader's tick hook. Read on the server thread although it could be read from
     * here: a server that hangs records no ticks, and its last values would look fine.
     */
    @Override
    public Performance performance() {
        return onServerThread(() -> {
            double ms = ticks.averageTickMs(CURRENT_SAMPLES);
            return new Performance(ticks.tps20(), ticks.tps1m(), ticks.tps5m(), ticks.tps15m(),
                    ms <= 0.0 ? -1.0 : Math.round(ms * 1000.0) / 1000.0);
        }, Performance.UNAVAILABLE);
    }

    // --- world state ------------------------------------------------------------------------

    @Override
    public String weather() {
        return onServerThread(() -> {
            ServerLevel overworld = server.getLevel(Level.OVERWORLD);
            if (overworld == null) return null;
            if (overworld.isThundering()) return "thunder";
            if (overworld.isRaining()) return "rain";
            return "clear";
        }, null);
    }

    @Override
    public long worldFullTime() {
        return onServerThread(() -> {
            ServerLevel overworld = server.getLevel(Level.OVERWORLD);
            return overworld == null ? -1L : dayTime.applyAsLong(overworld);
        }, -1L);
    }

    // --- players ------------------------------------------------------------------------------

    @Override
    public List<PlayerId> onlinePlayers() {
        return onServerThread(() -> {
            List<PlayerId> online = new ArrayList<>();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                online.add(VanillaBridge.id(player));
            }
            return online;
        }, null);
    }

    @Override
    public int maxPlayers() {
        return server.getPlayerList().getMaxPlayers();
    }

    @Override
    public PlayerManager players() {
        return players;
    }

    // --- chunks / entities -----------------------------------------------------------------

    @Override
    public Map<String, Integer> chunkCounts() {
        return perLevel(level -> level.getChunkSource().getLoadedChunksCount());
    }

    @Override
    public Map<String, Integer> entityCounts() {
        return perLevel(level -> {
            int n = 0;
            for (Entity ignored : level.getAllEntities()) n++;
            return n;
        });
    }

    private Map<String, Integer> perLevel(ToIntFunction<ServerLevel> counter) {
        return onServerThread(() -> {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (ServerLevel level : server.getAllLevels()) {
                counts.put(levelKey(level), counter.applyAsInt(level));
            }
            return counts;
        }, null);
    }

    /** Protocol keys for the vanilla dimensions; other dimensions use their id ("mod:name"). */
    static String levelKey(ServerLevel level) {
        var dim = level.dimension();
        if (dim.equals(Level.OVERWORLD)) return "world";
        if (dim.equals(Level.NETHER)) return "world_nether";
        if (dim.equals(Level.END)) return "world_the_end";
        // ResourceKey#toString() = "ResourceKey[minecraft:dimension / <id>]" on all supported versions
        String s = dim.toString();
        int slash = s.lastIndexOf(" / ");
        return slash >= 0 && s.endsWith("]") ? s.substring(slash + 3, s.length() - 1) : s;
    }
}
