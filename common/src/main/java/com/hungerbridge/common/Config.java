package com.hungerbridge.common;

import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.TokenManager;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runtime configuration from {@code config.yaml}, {@code security.yaml} and
 * {@code policies.yaml} in the platform's config directory. Missing files are created from
 * the templates bundled at {@code /autogen/*}; existing files are never overwritten.
 *
 * <p>{@link #load} and {@link #reload} share one parser. A reload applies everything that can
 * change at runtime (debug flag, player list cap, everything in security.yaml, policies);
 * {@code port} and {@code bind-address} need a restart and are reported as such.
 */
public final class Config {

    /**
     * What decides whether a request is allowed. A reload replaces all of it in one step, and a
     * request is judged by one of these: half of the old and half of the new configuration can
     * allow what neither of them does.
     */
    public record Rules(SecurityConfig security, TokensConfig policies) {
        /** Fails closed: anything but an IP address is refused, also in blacklist mode. */
        public boolean allowsAddress(String remoteIp) {
            return IpMatcher.isAddress(remoteIp) && IpMatcher.matchesAny(security.ips(), remoteIp) != security.blacklist();
        }
    }

    private final Path configDir;
    private final int port;
    private final String bindAddress;

    private volatile int playersMaxList;
    private volatile boolean debug;
    private volatile double tpsAlertThreshold;
    private volatile Rules rules = new Rules(SecurityConfig.refuseEveryone(), TokensConfig.empty());

    // set by the platform after loading
    private String platform = "unknown";
    private String minecraftVersion = "unknown";
    private String bridgeVersion = "unknown";
    private TokenManager tokenManager;

    private Config(Path configDir, int port, String bindAddress) {
        this.configDir = configDir;
        this.port = port;
        this.bindAddress = bindAddress;
    }

    /** @throws IllegalStateException when config.yaml is invalid, with a message for the server's admin */
    public static Config load(Path configDir, Logger logger) {
        try {
            Files.createDirectories(configDir);
            seedRuntimeConfigFromAutogen(configDir, logger);
            Path file = configDir.resolve("config.yaml");
            Map<String, Object> main;
            try {
                main = readMain(file, logger);
            } catch (YAMLException e) {
                throw new IllegalStateException(file + " is not valid YAML: " + e.getMessage(), e);
            }
            if (main == null) throw new IllegalStateException(file + " must be a YAML mapping");
            int port = port(main, 1913, file);
            String bind = String.valueOf(main.getOrDefault("bind-address", "127.0.0.1")).trim();
            Config cfg = new Config(configDir, port, bind.isEmpty() ? "127.0.0.1" : bind);
            cfg.apply(main);
            // An unusable file must never grant more than its administrator wrote. "Localhost only" would:
            // behind a proxy on this machine every client is local.
            SecurityConfig security = SecurityConfig.refuseEveryone();
            TokensConfig policies = TokensConfig.empty();
            try {
                security = readSecurity(configDir, logger);
            } catch (IOException | RuntimeException e) {
                if (logger != null) logger.error("The API refuses every request until this is fixed and \"/hb reload\" is run: " + e.getMessage());
            }
            try {
                policies = TokensConfig.load(configDir, logger);
            } catch (IOException e) {
                if (logger != null) logger.error("No token has permissions until this is fixed and reloaded: " + e.getMessage());
            }
            cfg.rules = new Rules(security, policies);
            return cfg;
        } catch (IOException e) {
            throw new RuntimeException("Failed to load HungerBridge config from " + configDir, e);
        }
    }

    /** Re-reads the files. Returns false and keeps <b>all</b> previous values if any file is invalid. */
    public synchronized boolean reload(Logger logger) {
        Map<String, Object> main;
        Rules newRules;
        int newPort;
        try {
            main = readMain(configDir.resolve("config.yaml"), logger);
            if (main == null) throw new IOException("config.yaml must be a YAML mapping");
            newPort = port(main, port, configDir.resolve("config.yaml"));
            newRules = new Rules(readSecurity(configDir, logger), TokensConfig.load(configDir, logger));
        } catch (IOException | RuntimeException e) {
            if (logger != null) logger.warn("Nothing was reloaded, the previous configuration stays active: " + e.getMessage());
            return false;
        }
        String newBind = String.valueOf(main.getOrDefault("bind-address", bindAddress)).trim();
        if (newPort != port || !newBind.equals(bindAddress)) {
            if (logger != null) logger.warn("port and bind-address changes take effect after a server restart");
        }
        rules = newRules;
        apply(main);
        if (logger != null) logger.info("Configuration reloaded");
        return true;
    }

    private void apply(Map<String, Object> main) {
        debug = Boolean.parseBoolean(String.valueOf(main.getOrDefault("debug", false)));
        Object players = main.get("players");
        playersMaxList = players instanceof Map<?, ?> p && p.get("max-list") instanceof Number n ? n.intValue() : 50;
        Object events = main.get("events");
        tpsAlertThreshold = events instanceof Map<?, ?> e && e.get("tps-alert-threshold") instanceof Number n ? n.doubleValue() : 15.0;
        configureTokenManager();
    }

    private void configureTokenManager() {
        if (tokenManager == null) return;
        tokenManager.setDebug(debug);
        tokenManager.setAllowedSkewSeconds(rules.security().skewSeconds());
    }

    private static int port(Map<String, Object> main, int fallback, Path file) {
        if (main.getOrDefault("port", fallback) instanceof Integer port && port >= 0 && port <= 65535) return port;
        throw new IllegalStateException("port must be a number from 0 to 65535 in " + file + ", got '" + main.get("port") + "'");
    }

    /**
     * Without type tags, which nothing here needs, and strict about a key that is there twice:
     * one of the two would be ignored, and maybe that is the one that was meant.
     *
     * @throws DuplicateKeyException when loading such a file
     */
    static Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        return new Yaml(new SafeConstructor(options));
    }

    /** config.yaml: a key that is there twice is reported, but doesn't keep the bridge from starting. */
    private static Map<String, Object> readMain(Path file, Logger logger) throws IOException {
        try {
            return readYaml(file, yaml());
        } catch (DuplicateKeyException e) {
            if (logger != null) logger.warn(file + ": " + e.getProblem() + " in line " + (e.getProblemMark().getLine() + 1) + ". The last one counts");
            return readYaml(file, new Yaml(new SafeConstructor(new LoaderOptions())));
        }
    }

    /** @throws IOException the file is missing or invalid, with a message for the server's admin */
    private static SecurityConfig readSecurity(Path configDir, Logger logger) throws IOException {
        Path file = configDir.resolve("security.yaml");
        if (!Files.exists(file)) throw new IOException("security.yaml is missing. A restart creates the default one");
        try {
            Map<String, Object> yaml = readYaml(file, yaml());
            if (yaml == null) throw new IOException("security.yaml is empty or not a YAML mapping. Delete it and restart for the default one");
            return SecurityConfig.parse(yaml, logger);
        } catch (YAMLException e) {
            throw new IOException("security.yaml is not valid YAML: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new IOException("security.yaml: " + e.getMessage(), e);
        }
    }

    /** The YAML mapping in {@code file}, {@code null} if the file is missing or not a mapping. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYaml(Path file, Yaml yaml) throws IOException {
        if (!Files.exists(file)) return null;
        try (InputStream in = Files.newInputStream(file)) {
            Object loaded = yaml.load(in);
            return loaded instanceof Map ? (Map<String, Object>) loaded : null;
        }
    }

    private static void seedRuntimeConfigFromAutogen(Path dir, Logger logger) throws IOException {
        List<String> copied = new ArrayList<>();
        for (String fileName : List.of("config.yaml", "policies.yaml", "security.yaml")) {
            java.net.URL template = Config.class.getResource("/autogen/" + fileName);
            Path target = dir.resolve(fileName);
            if (template == null || Files.exists(target)) continue;
            try (InputStream in = template.openStream()) {
                Files.copy(in, target);
                copied.add(fileName);
            }
        }
        if (logger != null && !copied.isEmpty()) logger.info("Created default " + String.join(", ", copied) + " in " + dir);
    }

    /** The current ones; what judges a request takes them from its {@code RequestState}. */
    public Rules rules() { return rules; }
    public Path getConfigDir() { return configDir; }
    public int getPort() { return port; }
    public String getBindAddress() { return bindAddress; }
    public int getPlayersMaxList() { return playersMaxList; }
    public boolean isDebug() { return debug; }
    /** 0 = no alerts. */
    public double getTpsAlertThreshold() { return tpsAlertThreshold; }
    public SecurityConfig getSecurity() { return rules.security(); }
    public TokensConfig getTokensConfig() { return rules.policies(); }

    public String getPlatform() { return platform; }
    public String getMinecraftVersion() { return minecraftVersion; }
    public String getVersion() { return bridgeVersion; }
    public TokenManager getTokenManager() { return tokenManager; }

    public void setPlatform(String platform) { this.platform = platform; }
    public void setMinecraftVersion(String minecraftVersion) { this.minecraftVersion = minecraftVersion; }
    public void setBridgeVersion(String bridgeVersion) { this.bridgeVersion = bridgeVersion; }

    public void setTokenManager(TokenManager tokenManager) {
        this.tokenManager = tokenManager;
        configureTokenManager();
    }
}
