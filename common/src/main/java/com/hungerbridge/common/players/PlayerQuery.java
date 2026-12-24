package com.hungerbridge.common.players;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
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

    private boolean matches(PlayerId id) {
        return uuid != null ? uuid.equals(id.uuid()) : name.equalsIgnoreCase(id.name());
    }

    /**
     * The one of {@code players} that is meant; {@code null} if none is. Upper and lower case
     * only matter if there are several: a server in offline mode can have both {@code Steve} and
     * {@code steve}, who are two players.
     *
     * @param id who a player is
     */
    public <P> P among(Iterable<? extends P> players, Function<P, PlayerId> id) {
        P otherCase = null;
        for (P player : players) {
            PlayerId candidate = id.apply(player);
            if (!matches(candidate)) continue;
            if (uuid != null || name.equals(candidate.name())) return player;
            if (otherCase == null) otherCase = player;
        }
        return otherCase;
    }

    /**
     * Whether {@code player}, who is {@link #among} those online, may not be the one that is
     * meant: in offline mode the server can know somebody else who has exactly this name and is
     * offline. Then {@link #resolve} has the answer.
     */
    public boolean isUnsure(PlayerId player, boolean offlineMode) {
        return offlineMode && uuid == null && !name.equals(player.name());
    }

    /**
     * A player who need not be online, from what this server knows. Mojang is never asked: that
     * would send names to a third party, and wait for it on the server thread.
     *
     * @param known       everybody the server knows, in this order: who is online, its
     *                    {@code usercache.json}, its ban list and whitelist
     * @param allowNew    accept a player this server has never seen: one named with both name and
     *                    UUID, or any valid name when {@code offlineMode}
     * @param offlineMode the server derives UUIDs from names
     */
    public PlayerId resolve(List<PlayerId> known, boolean allowNew, boolean offlineMode) throws PlayerException {
        // In online mode the cache also has the former holders of a name, so the first one counts.
        PlayerId player = offlineMode ? among(known, id -> id) : known.stream().filter(this::matches).findFirst().orElse(null);
        if (player != null) return player;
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
