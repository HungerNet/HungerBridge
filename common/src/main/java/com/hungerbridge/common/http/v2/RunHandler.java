package com.hungerbridge.common.http.v2;

import com.google.gson.JsonObject;
import com.hungerbridge.common.AuditLogger;
import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.TokensConfig;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.security.Permissions;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.List;

/**
 * {@code POST /server/run} — {@code {"command": "...", "show_console": false}} →
 * {@code {"ok": true, "output": ["...", ...]}}.
 *
 * <p>Runs with console permissions on the server thread (Folia: the global region). The
 * output is the command's feedback, captured from a dedicated command source; it is written
 * to the server console only when {@code show_console} is true. A command the server does
 * not finish within {@link CommandExecutor#COMMAND_TIMEOUT_MS} is a 504 {@code command_timeout};
 * its {@code reason} says whether the command never ran ({@code not_run}, and it won't later) or
 * is still at it ({@code still_running}). A policy's {@code allowed-commands} limits what its
 * tokens may run.
 */
public final class RunHandler extends ApiHandler {

    /** The longest command Minecraft itself takes (a command block's). */
    static final int MAX_COMMAND = 32_500;

    private final CommandExecutor executor;

    public RunHandler(Config config, Logger logger, CommandExecutor executor) {
        super(config, logger, "/server/run", "POST", Permissions.SERVER_RUN);
        this.executor = executor;
    }

    @Override
    protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        String command = requireString(body, "command");
        if (command.length() > MAX_COMMAND) {
            throw new HttpUtil.BadRequestException("Field 'command' must be at most " + MAX_COMMAND + " characters");
        }
        // Minecraft prints what it is given: an escape sequence would control the terminal of whoever reads the
        // console, and a carriage return without a newline would write over the beginning of the line.
        if (command.replace("\r\n", "\n").chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) {
            throw new HttpUtil.BadRequestException("Field 'command' must not contain control characters other than newlines and tabs");
        }
        boolean showConsole = optBoolean(body, "show_console", false);
        String tokenId = HttpUtil.authTokenId(ex);
        TokensConfig.TokenPolicy policy = HttpUtil.policy(HttpUtil.authToken(ex), RequestState.of(ex).rules(config));
        if (policy != null && policy.allowedCommands != null && !policy.allowedCommands.permits(command)) {
            HttpUtil.error(ex, 403, "forbidden", "The token's policy does not allow this command. It allows: "
                    + String.join(", ", policy.allowedCommands.names()), config, "command_not_allowed");
            return;
        }
        AuditLogger.logRun(config.getConfigDir(), "/server/run", ex.getRequestMethod(), HttpUtil.remoteIp(ex), tokenId, command, "executing");
        GameEvents.get().commandExecuted(tokenId, command);

        List<String> output;
        try {
            output = executor.run(command, showConsole);
        } catch (ServerTimeoutException e) {
            if (logger != null) logger.warn("Command from token " + tokenId + " timed out: " + e.getMessage());
            HttpUtil.error(ex, 504, "command_timeout", e.getMessage(), config, e.reason());
            return;
        }
        JsonObject resp = Json.obj("ok", true);
        resp.add("output", Json.GSON.toJsonTree(output));
        HttpUtil.writeJson(ex, 200, resp);
    }
}
