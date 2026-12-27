package com.hungerbridge.common.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Permission nodes checked by the HTTP API. Wildcards: {@code server.*}, {@code players.*}, {@code events.*},
 * {@code world.*}, {@code system.*}, {@code *}. Only the last one includes {@link #EXPLICIT_ONLY}.
 */
public final class Permissions {

    public static final String SERVER_PING = "server.ping";
    public static final String SERVER_META = "server.meta";
    public static final String SERVER_RUN = "server.run";
    public static final String SERVER_STOP = "server.stop";
    public static final String SERVER_LOG = "server.log";
    public static final String SERVER_STREAM = "server.stream";
    public static final String SERVER_STATUS = "server.status";
    public static final String PLAYERS_LIST = "players.list";
    public static final String PLAYERS_INFO = "players.info";
    public static final String PLAYERS_KICK = "players.kick";
    public static final String PLAYERS_BAN = "players.ban";
    public static final String PLAYERS_WHITELIST = "players.whitelist";
    public static final String PLAYERS_MESSAGE = "players.message";
    public static final String EVENTS_READ = "events.read";
    public static final String EVENTS_CHAT = "events.chat";
    public static final String EVENTS_AUDIT = "events.audit";
    public static final String WORLD_TPS = "world.tps";
    public static final String WORLD_MSPT = "world.mspt";
    public static final String WORLD_TIME = "world.time";
    public static final String WORLD_WEATHER = "world.weather";
    public static final String WORLD_CHUNKS = "world.chunks";
    public static final String WORLD_ENTITIES = "world.entities";
    public static final String SYSTEM_UPTIME = "system.uptime";
    public static final String SYSTEM_CPU = "system.cpu";
    public static final String SYSTEM_MEMORY = "system.memory";
    public static final String SYSTEM_GC = "system.gc";
    public static final String SYSTEM_THREADS = "system.threads";
    public static final String SYSTEM_NETWORK = "system.network";
    public static final String TOKENS_CREATE = "tokens.create";
    public static final String TOKENS_LIST = "tokens.list";
    public static final String TOKENS_ROTATE = "tokens.rotate";
    public static final String TOKENS_REVOKE = "tokens.revoke";

    /** Every node an endpoint checks. */
    public static final Set<String> KNOWN = Set.of(
            SERVER_PING, SERVER_META, SERVER_RUN, SERVER_STOP, SERVER_LOG, SERVER_STREAM, SERVER_STATUS,
            PLAYERS_LIST, PLAYERS_INFO, PLAYERS_KICK, PLAYERS_BAN, PLAYERS_WHITELIST, PLAYERS_MESSAGE,
            EVENTS_READ, EVENTS_CHAT, EVENTS_AUDIT,
            WORLD_TPS, WORLD_MSPT, WORLD_TIME, WORLD_WEATHER, WORLD_CHUNKS, WORLD_ENTITIES,
            SYSTEM_UPTIME, SYSTEM_CPU, SYSTEM_MEMORY, SYSTEM_GC, SYSTEM_THREADS, SYSTEM_NETWORK,
            TOKENS_CREATE, TOKENS_LIST, TOKENS_ROTATE, TOKENS_REVOKE);

    /**
     * Nodes that control the server, act on players or change tokens. Only their own name or {@code *} grants
     * them, so that nobody hands out control by writing {@code server.*} next to
     * {@code world.*}, and a policy with {@code players.*} from the time when that meant the
     * player list doesn't let its tokens ban.
     */
    public static final Set<String> EXPLICIT_ONLY = Set.of(SERVER_RUN, SERVER_STOP,
            PLAYERS_KICK, PLAYERS_BAN, PLAYERS_WHITELIST, PLAYERS_MESSAGE,
            TOKENS_CREATE, TOKENS_ROTATE, TOKENS_REVOKE);

    /**
     * Whether {@code granted} includes {@code node}, which can be a wildcard: only the same or a
     * wider one includes it, never a list of all its nodes, because it also grants later ones.
     */
    public static boolean matches(String node, Collection<String> granted) {
        if (node == null || node.isBlank() || granted == null) return false;
        for (String permission : granted) {
            if (permission == null || permission.isBlank()) continue;
            if (permission.equals("*") || permission.equals(node)) return true;
            if (permission.endsWith(".*") && !EXPLICIT_ONLY.contains(node)
                    && node.startsWith(permission.substring(0, permission.length() - 1))) return true;
        }
        return false;
    }

    /** What both lists grant: of a node and a wildcard that includes it, the node. */
    public static List<String> intersect(Collection<String> a, Collection<String> b) {
        List<String> both = new ArrayList<>();
        for (String node : normalize(a)) if (matches(node, b)) both.add(node);
        for (String node : normalize(b)) if (matches(node, a)) both.add(node);
        return normalize(both);
    }

    /** Trimmed, de-duplicated nodes in their original order. */
    public static List<String> normalize(Collection<String> granted) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (granted == null) return new ArrayList<>();
        for (String raw : granted) {
            if (raw != null && !raw.isBlank()) out.add(raw.trim());
        }
        return new ArrayList<>(out);
    }

    /** True if {@code node} can ever match an endpoint: a known node or a wildcard covering one. */
    public static boolean isMeaningful(String node) {
        if (node == null || node.isBlank()) return false;
        String p = node.trim();
        if ("*".equals(p) || KNOWN.contains(p)) return true;
        if (p.endsWith(".*")) {
            String prefix = p.substring(0, p.length() - 1);
            return KNOWN.stream().anyMatch(k -> k.startsWith(prefix));
        }
        return false;
    }

    private Permissions() {}
}
