package com.hungerbridge.common.testing;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.security.TokenManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-process bridge with a fake Minecraft backend, on a free port and without rate limits in the way. */
public final class TestBridge implements AutoCloseable {

    public final Path dir;
    public final FakeExecutor executor = new FakeExecutor();
    public final TokenManager tokens;
    public final BridgeServer server;
    public final List<String> logged = new CopyOnWriteArrayList<>();

    /** @param policies the entries of policies.yaml */
    public TestBridge(String policies) throws Exception {
        dir = Files.createTempDirectory("hb-test");
        Files.writeString(dir.resolve("config.yaml"), "port: 0\nbind-address: 127.0.0.1\nplayers:\n  max-list: 2\n");
        Files.writeString(dir.resolve("security.yaml"), "rate-limits:\n  per-ip:\n    burst: 1000\n    rps: 1000\n  per-token:\n    burst: 1000\n    rps: 1000\n");
        policies(policies);
        Logger logger = entry -> logged.add(entry.message());
        Config config = Config.load(dir, logger);
        tokens = new TokenManager(dir, logger);
        config.setTokenManager(tokens);
        config.setPlatform("test");
        config.setMinecraftVersion("26.3");
        config.setBridgeVersion("test-version");
        server = new BridgeServer(dir, config, logger, executor, () -> {});
        server.start();
    }

    /** Writes policies.yaml; {@code server.reloadConfig()} applies it. */
    public void policies(String policies) throws Exception {
        Files.writeString(dir.resolve("policies.yaml"), "policies:\n" + policies.indent(2));
    }

    /** A client with a new token that is named after its policy. */
    public SignedHttp client(String policy) {
        TokenManager.IssueResult issued = tokens.issueForPolicy(policy + "-" + tokens.listTokens().size(), policy, 0L, 300);
        return new SignedHttp("http://127.0.0.1:" + server.getPort(), issued.tokenId,
                tokens.consumePickup(issued.pickupId, issued.passkey).secret);
    }

    @Override
    public void close() {
        server.stop();
    }
}
