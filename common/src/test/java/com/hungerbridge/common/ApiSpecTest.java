package com.hungerbridge.common;

import com.hungerbridge.common.events.GameEvent;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code api/openapi.yaml} and {@code ENDPOINTS.md} describe the endpoints that exist, with
 * their methods and permissions. HungerBridgePy's live suite checks the responses.
 */
public final class ApiSpecTest {

    private static final Path REPOSITORY = repository();

    private static Path repository() {
        Path dir = Path.of("").toAbsolutePath();
        while (!Files.exists(dir.resolve("api/openapi.yaml"))) dir = dir.getParent();
        return dir;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> spec() throws Exception {
        return map(new Yaml().load(Files.readString(REPOSITORY.resolve("api/openapi.yaml"))));
    }

    /** {@code GET /ping} to its permission node ({@code null} = none). */
    private static Map<String, String> endpoints() throws Exception {
        Map<String, String> endpoints = new TreeMap<>();
        try (TestBridge bridge = new TestBridge("[]")) {
            for (ApiHandler h : bridge.server.handlers()) {
                assertNull(endpoints.put(h.method() + " " + h.path(), h.permission()), "registered twice: " + h.path());
            }
        }
        endpoints.put("GET /pickup/{id}", null);
        return endpoints;
    }

    @Test
    public void theSpecListsTheEndpointsThatExist() throws Exception {
        Map<String, String> described = new TreeMap<>();
        Set<String> ids = new TreeSet<>();
        map(spec().get("paths")).forEach((path, item) -> map(item).forEach((method, operation) -> {
            Map<String, Object> op = map(operation);
            described.put(method.toUpperCase(Locale.ROOT) + " " + path, (String) op.get("x-permission"));
            assertTrue(op.containsKey("x-permission") || op.containsKey("security"), path + " doesn't say what it needs");
            assertTrue(ids.add((String) op.get("operationId")), "operationId used twice: " + path);
            assertTrue(map(op.get("responses")).keySet().containsAll(List.of("200", "default")), path);
        }));
        assertEquals(endpoints(), described);
    }

    @Test
    public void everyReferenceInTheSpecResolves() throws Exception {
        Map<String, Object> spec = spec();
        List<String> references = new ArrayList<>();
        collectReferences(spec, references);
        assertFalse(references.isEmpty());
        for (String reference : references) {
            Object target = spec;
            for (String key : reference.substring(2).split("/")) {
                target = map(target).get(key);
                assertNotNull(target, reference);
            }
        }
    }

    private static void collectReferences(Object node, List<String> out) {
        if (node instanceof Map<?, ?> m) {
            if (m.get("$ref") instanceof String ref) out.add(ref);
            m.values().forEach(v -> collectReferences(v, out));
        } else if (node instanceof List<?> l) {
            l.forEach(v -> collectReferences(v, out));
        }
    }

    @Test
    public void theSpecListsTheEventTypesThatExist() throws Exception {
        Map<String, Object> ok = map(map(map(map(map(spec().get("paths")).get("/server/events")).get("get")).get("responses")).get("200"));
        Map<String, Object> stream = map(map(ok.get("content")).get("text/event-stream"));
        Set<String> described = new TreeSet<>(map(stream.get("x-events")).keySet());
        assertTrue(described.remove("ready"));
        assertEquals(Arrays.stream(GameEvent.Type.values()).map(GameEvent.Type::wireName).collect(Collectors.toCollection(TreeSet::new)), described);
        String document = Files.readString(REPOSITORY.resolve("ENDPOINTS.md"));
        for (String type : described) assertTrue(document.contains("| `" + type + "`"), "ENDPOINTS.md does not explain " + type);
        for (Object node : map(stream.get("x-event-permissions")).values()) assertTrue(Permissions.KNOWN.contains(node), node.toString());
    }

    @Test
    public void endpointsMdListsTheEndpointsThatExist() throws Exception {
        String document = Files.readString(REPOSITORY.resolve("ENDPOINTS.md"));
        Map<String, String> described = new TreeMap<>();
        Matcher row = Pattern.compile("(?m)^\\| `(GET|POST) (/[^`?]*)[^`]*` \\| (?:`([a-z.]+)`|—)").matcher(document);
        while (row.find()) described.put(row.group(1) + " " + row.group(2).replace("<id>", "{id}"), row.group(3));
        assertEquals(endpoints(), described);
        for (String node : Permissions.KNOWN) assertTrue(document.contains("`" + node + "`"), node);
    }

    @Test
    public void everyPermissionNodeIsUsed() throws Exception {
        Set<String> used = new TreeSet<>(endpoints().values().stream().filter(n -> n != null).toList());
        used.add(Permissions.EVENTS_CHAT);
        used.add(Permissions.EVENTS_AUDIT);
        // They add something to what their .basic shows.
        used.add(Permissions.SERVER_STATUS);
        used.add(Permissions.PLAYERS_INFO);
        assertEquals(new TreeSet<>(Permissions.KNOWN), used);
    }
}
