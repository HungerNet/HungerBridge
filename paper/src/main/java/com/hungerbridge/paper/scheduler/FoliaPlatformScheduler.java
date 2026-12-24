package com.hungerbridge.paper.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Folia: regionized multithreading. Never touches {@code BukkitScheduler} (it throws on
 * Folia). Uses only the Paper threaded-regions API, which is present in the Paper API
 * jar the plugin is compiled against, so the same jar runs on Paper and Folia.
 */
final class FoliaPlatformScheduler implements PlatformScheduler {

    private final Plugin plugin;

    FoliaPlatformScheduler(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String platformName() {
        return "folia";
    }

    @Override
    public boolean isFolia() {
        return true;
    }

    @Override
    public void runGlobal(Runnable task) {
        if (Bukkit.isGlobalTickThread()) {
            task.run();
        } else {
            Bukkit.getGlobalRegionScheduler().execute(plugin, task);
        }
    }

    @Override
    public void runInWorld(World world, Runnable task) {
        int chunkX;
        int chunkZ;
        try {
            Location spawn = world.getSpawnLocation();
            chunkX = spawn.getBlockX() >> 4;
            chunkZ = spawn.getBlockZ() >> 4;
        } catch (RuntimeException e) {
            chunkX = 0;
            chunkZ = 0;
        }
        if (Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
            task.run();
        } else {
            Bukkit.getRegionScheduler().execute(plugin, world, chunkX, chunkZ, task);
        }
    }

    @Override
    public void runForPlayer(Player player, Runnable task, Runnable gone) {
        if (!player.getScheduler().execute(plugin, task, gone, 1L)) gone.run();
    }
}
