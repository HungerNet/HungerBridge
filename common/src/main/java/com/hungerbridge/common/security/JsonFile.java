package com.hungerbridge.common.security;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** A map kept as one JSON object in a file that only the server's user can read. */
final class JsonFile<T> {

    private static final Gson GSON = new Gson();

    final Path path;
    private final TypeToken<Map<String, T>> type;
    private final Logger logger;

    JsonFile(Path path, TypeToken<Map<String, T>> type, Logger logger) {
        this.path = path;
        this.type = type;
        this.logger = logger;
    }

    /** The file's entries. Creates it when missing; a damaged file is kept as {@code <name>.damaged}. */
    Map<String, T> read() {
        try {
            if (!Files.exists(path)) {
                PrivateFiles.write(path, "{}".getBytes(StandardCharsets.UTF_8));
                if (logger != null) logger.info("Created " + path);
                return Map.of();
            }
            PrivateFiles.createFile(path); // restricts the existing file
            Map<String, T> loaded = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), type.getType());
            if (loaded == null) return Map.of();
            loaded.values().removeIf(Objects::isNull);
            return loaded;
        } catch (IOException | RuntimeException e) {
            if (logger != null) logger.error("Failed to load " + path + ": " + e.getMessage());
            try {
                // The next save would replace it.
                PrivateFiles.write(path.resolveSibling(path.getFileName() + ".damaged"), Files.readAllBytes(path));
            } catch (IOException ignored) {
                // nothing left to keep
            }
            return Map.of();
        }
    }

    void write(Map<String, T> entries) throws IOException {
        PrivateFiles.write(path, GSON.toJson(entries).getBytes(StandardCharsets.UTF_8));
    }
}
