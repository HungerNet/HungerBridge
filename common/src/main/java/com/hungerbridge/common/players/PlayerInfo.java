package com.hungerbridge.common.players;

/**
 * What the server knows about a player.
 *
 * @param ban  {@code null} if not banned
 * @param live {@code null} while the player is offline
 */
public record PlayerInfo(PlayerId id, boolean op, boolean whitelisted, Ban ban, Live live) {

    /** @param created epoch seconds
     *  @param expires epoch seconds, 0 = never */
    public record Ban(String reason, String source, long created, long expires) {}

    /** @param world protocol world key, like the keys of {@code /world/chunks} */
    public record Live(String gamemode, String world, double x, double y, double z,
                       double health, int food, int level, int pingMs) {}
}
