package com.hungerbridge.common.security;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * The {@code allowed-commands} of a policy: the names of the commands its tokens may run through
 * {@code /server/run}. Only the name counts, not the arguments. A name means Minecraft's own
 * command ({@code list} is also {@code minecraft:list}); a plugin's namespace has to be written
 * out, because {@code someplugin:list} is another command.
 */
public final class AllowedCommands {

    /** Commands that run other commands: allowing one would allow everything. */
    private static final Set<String> WRAPPERS = Set.of("execute", "function", "return", "schedule", "debug");

    private final Set<String> names;

    private AllowedCommands(Set<String> names) {
        this.names = names;
    }

    /** @throws IllegalArgumentException an entry that isn't a command name, with a message for the server's admin */
    public static AllowedCommands parse(List<?> entries) {
        Set<String> names = new TreeSet<>();
        for (Object entry : entries) {
            String text = entry == null ? "" : String.valueOf(entry).trim();
            if (text.isEmpty() || text.contains(" ")) {
                throw new IllegalArgumentException("'" + text + "' is not a command name. Write only the name, without arguments");
            }
            String name = name(text);
            if (WRAPPERS.contains(name)) {
                throw new IllegalArgumentException("'" + text + "' can run any other command, so it can't be in the list. Remove allowed-commands to allow everything");
            }
            names.add(name);
        }
        return new AllowedCommands(names);
    }

    public boolean permits(String command) {
        return names.contains(name(command));
    }

    /** Sorted. */
    public List<String> names() {
        return List.copyOf(names);
    }

    /**
     * The first word without the slash that the platforms accept in front of a command. Nothing
     * else is trimmed: what doesn't start with a listed name is refused.
     */
    static String name(String command) {
        String text = command.startsWith("/") ? command.substring(1) : command;
        int space = text.indexOf(' ');
        String name = (space < 0 ? text : text.substring(0, space)).toLowerCase(Locale.ROOT);
        return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
    }
}
