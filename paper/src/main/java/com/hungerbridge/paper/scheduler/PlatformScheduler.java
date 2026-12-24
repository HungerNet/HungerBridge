package com.hungerbridge.paper.scheduler;

import com.hungerbridge.common.ServerTask;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Thread-affinity abstraction for the Bukkit family.
 *
 * <p>HungerBridge serves HTTP requests on its own worker threads, but most server state
 * may only be touched from the thread that owns it:
 * <ul>
 *   <li><b>Paper / Purpur</b>: everything belongs to the single main thread
 *       ({@link BukkitPlatformScheduler}).</li>
 *   <li><b>Folia</b>: there is no main thread. Server-wide state (console commands,
 *       world time/weather, bans, the whitelist) belongs to the <i>global region</i>,
 *       chunks/entities belong to the <i>region</i> that owns their location, and
 *       {@code BukkitScheduler} throws {@link UnsupportedOperationException}
 *       ({@link FoliaPlatformScheduler}).</li>
 * </ul>
 *
 * Implementations only decide where something runs; waiting for it is up to {@link ServerTask}.
 */
public interface PlatformScheduler {

    /** Class that only exists on Folia (and its forks). */
    String FOLIA_MARKER_CLASS = "io.papermc.paper.threadedregions.RegionizedServer";

    static boolean isFoliaRuntime() {
        try {
            Class.forName(FOLIA_MARKER_CLASS, false, PlatformScheduler.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    static PlatformScheduler create(Plugin plugin) {
        return isFoliaRuntime() ? new FoliaPlatformScheduler(plugin) : new BukkitPlatformScheduler(plugin);
    }

    /** "paper" or "folia", reported as the platform in {@code /server/meta}. */
    String platformName();

    boolean isFolia();

    /** On the thread that owns server-wide state; at once when already on it. */
    void runGlobal(Runnable task);

    /** On the thread that owns {@code world}'s spawn region; at once when already on it. */
    void runInWorld(World world, Runnable task);

    /**
     * On the thread that owns {@code player}.
     *
     * @param gone runs instead if the player has left
     */
    void runForPlayer(Player player, Runnable task, Runnable gone);

    default <T> ServerTask<T> submitGlobal(Callable<T> work) {
        return submit(work, this::runGlobal);
    }

    default <T> ServerTask<T> submitInWorld(World world, Callable<T> work) {
        return submit(work, task -> runInWorld(world, task));
    }

    /** @param gone what the task fails with if the player has left */
    default <T> ServerTask<T> submitForPlayer(Player player, Callable<T> work, Exception gone) {
        return submit(work, task -> runForPlayer(player, task, () -> task.fail(gone)));
    }

    private static <T> ServerTask<T> submit(Callable<T> work, Consumer<ServerTask<T>> run) {
        ServerTask<T> task = new ServerTask<>(work);
        try {
            run.accept(task);
        } catch (RuntimeException e) { // plugin disabled / server shutting down
            task.refuse();
        }
        return task;
    }
}
