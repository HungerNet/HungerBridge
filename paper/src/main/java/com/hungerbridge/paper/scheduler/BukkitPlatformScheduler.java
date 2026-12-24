package com.hungerbridge.paper.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Paper / Purpur: a single main thread owns all state. */
final class BukkitPlatformScheduler implements PlatformScheduler {

    private final Plugin plugin;

    BukkitPlatformScheduler(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String platformName() {
        return "paper";
    }

    @Override
    public boolean isFolia() {
        return false;
    }

    @Override
    public void runGlobal(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    @Override
    public void runInWorld(World world, Runnable task) {
        runGlobal(task);
    }

    @Override
    public void runForPlayer(Player player, Runnable task, Runnable gone) {
        runGlobal(() -> (player.isOnline() ? task : gone).run());
    }
}
