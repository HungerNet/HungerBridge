package com.hungerbridge.paper;

import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.ServerTask;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.paper.scheduler.PlatformScheduler;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandException;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;

/**
 * Paper / Purpur / Folia implementation. Every access to game state goes through
 * {@link PlatformScheduler}, so the same code is correct on the single-threaded Paper
 * main loop and on Folia's regionized threads. Only Bukkit/Paper API is used (no NMS),
 * which keeps the plugin independent of server internals across Minecraft versions.
 */
public final class PaperCommandExecutor implements CommandExecutor {

    private final PlatformScheduler scheduler;
    private final PlayerManager players;

    public PaperCommandExecutor(PlatformScheduler scheduler) {
        this.scheduler = scheduler;
        this.players = new PaperPlayers(scheduler);
    }

    // --- commands -------------------------------------------------------------------

    /**
     * Runs as a feedback-forwarding sender ({@link Bukkit#createCommandSender}): operator
     * permissions like the console, but feedback (vanilla and plugin commands) is delivered to
     * this callback instead of the console. With {@code showConsole} each feedback component is
     * also sent to the console sender. Dispatch happens on the main thread (Paper/Purpur) or
     * the global region (Folia).
     */
    @Override
    public List<String> run(String command, boolean showConsole) throws ServerTimeoutException {
        List<String> lines = new ArrayList<>();
        CommandSender sender = Bukkit.createCommandSender(component -> {
            String text = PlainTextComponentSerializer.plainText().serialize(component);
            synchronized (lines) {
                lines.addAll(List.of(text.split("\n", -1)));
            }
            if (showConsole) Bukkit.getConsoleSender().sendMessage(component);
        });
        // Fabric's performPrefixedCommand accepts "/list" and "list"; Bukkit only the latter.
        String commandLine = command.startsWith("/") ? command.substring(1) : command;
        try {
            scheduler.submitGlobal(() -> {
                dispatch(sender, commandLine);
                return null;
            }).await(COMMAND_TIMEOUT_MS);
        } catch (ExecutionException e) {
            throw new IllegalStateException("The command failed", e.getCause());
        }
        synchronized (lines) {
            return List.copyOf(lines);
        }
    }

    /**
     * Like typing {@code command} on the console, which says what is wrong with an unknown or a
     * mistyped one. Bukkit returns {@code false} for the former and throws for the latter.
     */
    private static void dispatch(CommandSender sender, String command) {
        // White space as Bukkit sees it. With a newline, the rest could pass for a line of the console.
        String line = command.replaceAll("[\\s\\u00a0]+", " ").strip();
        try {
            if (line.isEmpty() || !Bukkit.dispatchCommand(sender, command)) {
                complain(sender, Component.translatable("command.unknown.command"), line, 0);
            }
        } catch (CommandException e) {
            if (!(e.getCause() instanceof CommandSyntaxException mistake)) throw e;
            complain(sender, MessageComponentSerializer.message().deserialize(mistake.getRawMessage()), mistake.getInput(), mistake.getCursor());
        }
    }

    /** Minecraft's two messages: what is wrong, and the command from ten characters before the mistake on. */
    private static void complain(CommandSender sender, Component message, String input, int cursor) {
        Component red = Component.empty().color(NamedTextColor.RED);
        sender.sendMessage(red.append(message));
        if (input == null || cursor < 0) return;
        int start = Math.max(0, Math.min(input.length(), cursor) - 10);
        sender.sendMessage(red.append(Component.text((start > 0 ? "..." : "") + input.substring(start)))
                .append(Component.translatable("command.context.here")));
    }

    // --- TPS / MSPT -------------------------------------------------------------------

    private World overworld() {
        List<World> worlds = Bukkit.getWorlds();
        return worlds.isEmpty() ? null : worlds.get(0);
    }

    /**
     * On Folia, TPS and tick time are tracked per region, so they are read from the region that
     * owns the overworld spawn.
     */
    @Override
    public Performance performance() {
        World world = overworld();
        if (world == null) return Performance.UNAVAILABLE;
        return scheduler.submitInWorld(world, () -> {
            double[] tps = Bukkit.getServer().getTPS(); // 1m, 5m, 15m
            double mspt = Bukkit.getServer().getAverageTickTime();
            boolean known = Double.isFinite(mspt) && mspt > 0.0;
            double tps1m = tpsAt(tps, 0);
            return new Performance(known ? clampTps(1000.0 / mspt) : tps1m, tps1m, tpsAt(tps, 1), tpsAt(tps, 2),
                    known ? Math.round(mspt * 1000.0) / 1000.0 : -1.0);
        }).awaitOr(Performance.UNAVAILABLE, METRIC_TIMEOUT_MS);
    }

    private static double tpsAt(double[] tps, int index) {
        return tps == null || tps.length <= index ? -1.0 : clampTps(tps[index]);
    }

    private static double clampTps(double raw) {
        if (!Double.isFinite(raw) || raw <= 0.0) return -1.0;
        return Math.round(Math.min(20.0, raw) * 10.0) / 10.0;
    }

    // --- world state ------------------------------------------------------------------

    @Override
    public String weather() {
        World world = overworld();
        if (world == null) return null;
        return scheduler.submitGlobal(() -> world.isThundering() ? "thunder" : world.hasStorm() ? "rain" : "clear").awaitOr(null, METRIC_TIMEOUT_MS);
    }

    @Override
    public long worldFullTime() {
        World world = overworld();
        if (world == null) return -1L;
        return scheduler.submitGlobal(world::getFullTime).awaitOr(-1L, METRIC_TIMEOUT_MS);
    }

    // --- players ----------------------------------------------------------------------

    @Override
    public List<PlayerId> onlinePlayers() {
        // The online-player view is a concurrent snapshot on Paper and Folia.
        List<PlayerId> online = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            online.add(PaperPlayers.id(p));
        }
        return online;
    }

    @Override
    public int maxPlayers() {
        return Bukkit.getMaxPlayers();
    }

    @Override
    public PlayerManager players() {
        return players;
    }

    // --- chunks / entities --------------------------------------------------------------

    @Override
    public Map<String, Integer> chunkCounts() {
        return perWorld(World::getChunkCount);
    }

    @Override
    public Map<String, Integer> entityCounts() {
        return perWorld(World::getEntityCount);
    }

    private Map<String, Integer> perWorld(ToIntFunction<World> counter) {
        Map<String, ServerTask<Integer>> tasks = new LinkedHashMap<>();
        worldKeys().forEach((key, world) -> tasks.put(key, scheduler.submitInWorld(world, () -> counter.applyAsInt(world))));
        // One deadline for all worlds, however many there are.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METRIC_TIMEOUT_MS);
        Map<String, Integer> counts = new LinkedHashMap<>();
        tasks.forEach((key, task) -> counts.put(key,
                task.awaitOr(-1, Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())))));
        return counts;
    }

    /**
     * Maps worlds to the protocol keys {@code world}, {@code world_nether} and
     * {@code world_the_end} by environment (independent of {@code level-name}); any
     * additional worlds are reported under their own name.
     */
    static Map<String, World> worldKeys() {
        Map<String, World> out = new LinkedHashMap<>();
        for (World world : Bukkit.getWorlds()) {
            if (world == null) continue;
            String key = switch (world.getEnvironment()) {
                case NORMAL -> "world";
                case NETHER -> "world_nether";
                case THE_END -> "world_the_end";
                default -> world.getName();
            };
            if (out.containsKey(key)) key = world.getName();
            out.putIfAbsent(key, world);
        }
        return out;
    }
}
