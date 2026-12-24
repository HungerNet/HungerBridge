package com.hungerbridge.common.http.v2;

import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.events.GameEvent;
import com.hungerbridge.common.events.GameEvent.Type;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.TokenManager;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * {@code GET /server/events?types=player_join,player_leave} — what happens in the game, as typed
 * events. Without {@code types}: every type the token may see. Chat needs {@code events.chat};
 * what tokens do ({@code command_executed}, {@code player_action}) needs {@code events.audit}.
 * See {@link SseHandler}.
 */
public final class EventsHandler extends SseHandler<GameEvent> {

    public EventsHandler(Config config, Logger logger) {
        super(config, logger, "/server/events", Permissions.EVENTS_READ, GameEvents.get());
    }

    /** The node a type needs besides {@code events.read}; {@code null} if none. */
    static String permission(Type type) {
        return switch (type) {
            case PLAYER_CHAT -> Permissions.EVENTS_CHAT;
            case COMMAND_EXECUTED, PLAYER_ACTION -> Permissions.EVENTS_AUDIT;
            default -> null;
        };
    }

    @Override
    Predicate<GameEvent> filter(HttpExchange ex) throws IOException {
        TokenManager.Token token = HttpUtil.authToken(ex);
        String types = queryParameter(ex, "types");
        Set<Type> wanted = EnumSet.allOf(Type.class);
        if (types != null) {
            wanted = EnumSet.noneOf(Type.class);
            for (String name : types.split(",", -1)) wanted.add(type(name));
            // Asked for by name, a type that never arrives would look like nothing happened.
            for (Type type : wanted) {
                if (permitted(type, token)) continue;
                HttpUtil.error(ex, 403, "forbidden", "Token lacks permission '" + permission(type) + "' for " + type.wireName(), config);
                return null;
            }
        }
        Set<Type> selected = wanted;
        return event -> selected.contains(event.kind()) && permitted(event.kind(), token);
    }

    private boolean permitted(Type type, TokenManager.Token token) {
        String node = permission(type);
        return node == null || Permissions.matches(node, HttpUtil.mergedPermissions(token, config));
    }

    private static Type type(String name) throws HttpUtil.BadRequestException {
        List<Type> types = Arrays.asList(Type.values());
        return types.stream().filter(t -> t.wireName().equals(name)).findFirst().orElseThrow(() ->
                new HttpUtil.BadRequestException("Unknown event type '" + (name.length() > 64 ? name.substring(0, 64) + "..." : name) + "'. Known are "
                        + String.join(", ", types.stream().map(Type::wireName).toList())));
    }
}
