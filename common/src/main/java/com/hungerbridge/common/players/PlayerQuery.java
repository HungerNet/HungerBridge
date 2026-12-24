package com.hungerbridge.common.players;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The player a request names: by name, by UUID, or by both for a player this server has never
 * seen. At least one is not null.
 */
public record PlayerQuery(String name, UUID uuid) {

    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final int MAX_NAME = 64;

    /**
     * @param player a name or a UUID
     * @param uuid   the UUID that belongs to the name, or {@code null}
     * @throws IllegalArgumentException with a message for the client
     */
    public static PlayerQuery parse(String player, String uuid) {
        if (uuid != null && !UUID_FORMAT.matcher(uuid).matches()) throw new IllegalArgumentException("Field 'uuid' must be a UUID with dashes");
        if (UUID_FORMAT.matcher(player).matches()) {
            if (uuid != null) throw new IllegalArgumentException("Field 'uuid' goes with a name in 'player', not with another UUID");
            return new PlayerQuery(null, UUID.fromString(player));
        }
        if (player.length() > MAX_NAME || player.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
            throw new IllegalArgumentException("Field 'player' must be a player name or a UUID with dashes");
        }
        return new PlayerQuery(player, uuid == null ? null : UUID.fromString(uuid));
    }

    public boolean matches(PlayerId id) {
        return uuid != null ? uuid.equals(id.uuid()) : name.equalsIgnoreCase(id.name());
    }

    /**
     * An offline player, from what this server has stored. Mojang is never asked: that would
     * send names to a third party, and wait for it on the server thread.
     *
     * @param cache       the server's {@code usercache.json}
     * @param listed      the players on its ban list and whitelist
     * @param allowNew    accept a player this server has never seen: one named with both name and
     *                    UUID, or any valid name when {@code offlineMode}
     * @param offlineMode the server derives UUIDs from names
     */
    public PlayerId resolve(UserCache cache, Collection<PlayerId> listed, boolean allowNew, boolean offlineMode) throws PlayerException {
        PlayerId known = cache.find(this);
        if (known != null) return known;
        for (PlayerId id : listed) {
            if (matches(id)) return id;
        }
        if (allowNew && name != null && name.length() <= 16 && name.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            if (uuid != null) return new PlayerId(name, uuid);
            if (offlineMode) return new PlayerId(name, offlineUuid(name));
        }
        throw PlayerException.notFound(this);
    }

    /** The UUID a server in offline mode gives {@code name}. */
    public static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        return name != null ? name : uuid.toString().toLowerCase(Locale.ROOT);
    }
}
