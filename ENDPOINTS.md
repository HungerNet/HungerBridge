# HungerBridge HTTP API — protocol v2

Base URL: `http://<bind-address>:<port>` (default `http://127.0.0.1:1913`). Every response
carries `X-HungerBridge-Protocol: 2`; clients must reject other versions (HungerBridgePy
raises `HungerBridgeProtocolError`). HungerBridge 5.x speaks protocol 2. Python examples use
[HungerBridgePy](https://github.com/HungerNet/HungerBridgePy) 2.x.

[`api/openapi.yaml`](api/openapi.yaml) describes the same API for programs (OpenAPI 3.1).

## Conventions

* JSON keys are `snake_case`.
* **Success**: a flat JSON object with `"ok": true` plus endpoint fields.
* **Error**: `{"ok": false, "error": "<code>", "message": "<text>", "reason": "<optional>"}`

| HTTP | `error` | `reason` / notes |
|---|---|---|
| 400 | `bad_request` | body is not a JSON object or has more than 64 values or 8 levels, a query of more than 4096 characters or 64 parameters, a field has the wrong type or an invalid value, a required field is missing |
| 401 | `unauthorized` | `missing_credentials`, `invalid_credentials` (unknown token *or* bad signature — deliberately indistinguishable), `timestamp_out_of_range`, `nonce_replay`, `token_revoked`, `token_expired`, `auth_version_too_old` / `auth_version_unsupported`, `query_not_signed` |
| 403 | `forbidden` | token lacks the endpoint's permission node; `ip_not_allowed` (security.yaml `ips`), `ip_not_allowed_for_token` and `command_not_allowed` (the token's policy); `permission_not_held`, `expiry_too_late`, `too_many_tokens`, `rate_limit_too_high` and `request_id_used` (`/auth/tokens`); `token_not_active` (`/auth/tokens/rotate` and `/update`) |
| 404 | `not_found` | unknown endpoint or pickup; `token_not_found` (`/auth/tokens/*`: the token did not create one with that id) |
| 404 | `player_not_found` / `player_not_online` | `/players/*` |
| 405 | `method_not_allowed` | `Allow` header names the method |
| 413 | `request_too_large` | body > 256 KiB |
| 429 | `rate_limited` | `Retry-After` header (seconds) is always sent |
| 500 | `internal_error` | |
| 503 | `too_many_clients` / `unavailable` | stream limit reached (64, and 16 per token, each for `/server/stream` and `/server/events`) / token manager not ready |
| 504 | `command_timeout` | `/server/run`: the command did not finish within 5 s; `not_run` (the server thread never got to it, or the server is stopping; it will not run later) or `still_running` (its result is unknown) |
| 504 | `server_timeout` | `/players/*`: the same, with the same reasons |

## Authentication (HMAC-SHA256)

Headers: `X-Auth-Id` (token id), `X-Auth-Timestamp` (unix seconds), `X-Auth-Nonce` (unique
per request), `X-Auth-Signature` = lower-case hex `HMAC-SHA256(secret, string_to_sign)`:

```
string_to_sign = METHOD "\n" path "\n" timestamp "\n" nonce "\n" canonical_body
```

* `path`: request path without query/fragment, leading `/`, no trailing `/`. Endpoint paths
  never contain percent escapes; one that does is a 404.
* `canonical_body`: empty for GET; otherwise the JSON body with object keys sorted (UTF-16
  order), no whitespace, `"` `\` and `\b \f \n \r \t` escaped as usual, and every other
  character below U+0020 or above U+007F written as a lower-case `\uXXXX` escape
  (characters outside the BMP as a UTF-16 surrogate pair). Send exactly this text as the body.
* `secret`: the token secret from the pickup, 64 hex characters (decode → 32-byte key).
  Clients take the token id and the secret as two separate values.

`X-Auth-Id` and `X-Auth-Nonce` have at most 128 characters.

**Signature version 2** also covers the query string. Send `X-Auth-Version: 2` and sign

```
string_to_sign = METHOD "\n" path "\n" canonical_query "\n" timestamp "\n" nonce "\n" canonical_body
```

`canonical_query`: split the raw query on `&` (skip empty items) and each item on its first
`=`, percent-decode both parts (UTF-8, `+` is a literal plus), sort by key, then value (UTF-16
order), encode everything except `A-Z a-z 0-9 - . _ ~` again with upper-case hex, and join
as `key=value` with `&`. Example: `?history=50&b=x%20y` → `b=x%20y&history=50`; no query → an
empty line. Without the header a request uses version 1 (above). Version 1 does not cover the
query string, so a version 1 request that has one is refused (`query_not_signed`). `/server/meta` lists the accepted `auth_versions`; `min-auth-version: 2` in
`security.yaml` refuses version 1.

Checks, in order: address allowed by `ips` → per-address rate limit → endpoint and method → credentials
present → size of the query → body → timestamp within `skew-seconds` (default 300) → token + signature →
revocation / expiry → nonce not seen before → address allowed by the policy → per-token rate limit →
permission node. A nonce is recorded once its request has passed the rate limits, so a throttled request can
be sent again as it is. Golden test vectors: `common/src/test/resources/protocol-vectors.json`
(shared with HungerBridgePy).

### Tokens

`/hb token create <tokenId> <policyId> [expirySeconds]` (server console only) prints a
pickup URL. `GET /pickup/<uuid>?passkey=<hex>` (unauthenticated, single use, expires after
5 minutes) → `{"ok": true, "token_id": "...", "token_secret": "<64 hex>"}`. The passkey can be
sent as the header `X-Pickup-Passkey` instead, which keeps it out of proxy access logs.
If nobody uses the link of a new token before it expires, the token is removed too, and its id is free again. A
token that was in use before `/hb token rotate` stays.

```python
client = BridgeClient.fromPickup("http://127.0.0.1:1913/pickup/<uuid>?passkey=<hex>")
```

A token with the node `tokens.create` can create others through [`POST /auth/tokens`](#post-authtokens), and
[manage](#manage-tokens-authtokens) them with `tokens.list`, `tokens.rotate` and `tokens.revoke`.

### Permission nodes

`server.ping`, `server.meta`, `server.status`, `server.status.basic`, `server.run`, `server.stop`, `server.log`,
`server.stream`, `events.read`, `events.chat`, `events.audit`, `players.list`, `players.info`,
`players.info.basic`, `players.kick`, `players.ban`, `players.whitelist`, `players.whitelist.read`, `players.message`,
`players.hidden`, `players.hide`, `world.tps`,
`world.mspt`, `world.time`, `world.weather`, `world.chunks`, `world.entities`,
`system.uptime`, `system.cpu`, `system.memory`, `system.gc`, `system.threads`,
`system.network`, `tokens.create`, `tokens.list`, `tokens.rotate`,
`tokens.revoke`. Wildcards: `server.*`, `events.*`, `players.*`, `world.*`, `system.*`, `tokens.*`, `*`.

`server.*` does not include `server.run` and `server.stop`, and `players.*` does not include
`players.kick`, `players.ban`, `players.whitelist` (and `players.whitelist.read`), `players.message`, `players.hidden` and
`players.hide`: only their own name or `*` grants them. The same goes for `tokens.create`, `tokens.rotate` and
`tokens.revoke`, so `tokens.*` is only `tokens.list`. `players.*` does include `players.info`, which tells where a player is, and `events.*`
what players say. `server.stream`, also in `server.*`, is the whole console: the chat, the IP address of every player
who joins and, on Paper, the commands that players type, private messages included. A wildcard also grants the nodes that
later versions add to its group, so list nodes by name for a token that should never get more. `/auth/check` needs no
node.

Three nodes are a part of another one, which includes them:

| Node | Without |
|---|---|
| `server.status.basic` | the players' names: `players` in `/server/status` is null |
| `players.info.basic` | where the player is: `world`, `x`, `y` and `z` in `/players/info` are null |
| `players.whitelist.read` | changing the whitelist |

### Limits of a policy

All optional, in `policies.yaml`:

```yaml
policies:
  - id: discord-bot
    permissions: ["server.run", "players.list", "events.read"]
    allowed-ips: [203.0.113.7, 10.0.1.0/24]
    rate-limit: {burst: 30, rps: 10}
    allowed-commands: [list, say, whitelist]
  - id: issuer
    permissions: ["tokens.create", "tokens.list", "tokens.revoke", "players.list"]
    allowed-ips: [203.0.113.8]
    created-tokens:
      max: 500
      rate-limit: {burst: 20, rps: 5}
      allowed-ips: [0.0.0.0/0, "::/0"]
```

* `allowed-ips`: where its tokens may connect from. It applies in addition to `ips` in
  `security.yaml`, so an address must pass both. An empty list admits nobody. It does not apply to the pickup
  link of a new token, which has no signature yet.
* `rate-limit`: replaces `per-token` of `security.yaml` for its tokens. Each token has its own bucket, but shares it with those it
  creates through `/auth/tokens`, unless `created-tokens` says otherwise. `per-ip`
  still applies as well, so raise it too for a client that needs more than that.
* `allowed-commands`: what its tokens may run through `/server/run`. An empty list allows nothing.
  * Only the command's name counts, in any case, with or without `/`. Its arguments are not checked:
    `whitelist` allows `whitelist off` too.
  * A name means Minecraft's own command (`list` is also `minecraft:list`). For the command of a plugin
    with a prefix, list it with the prefix (`essentials:home`).
  * `execute`, `function`, `return`, `schedule` and `debug` can't be listed because they run other
    commands. `setblock`, `fill`, `clone`, `data`, `summon`, `give`, `loot`, `item` and `place` can create command
    blocks or other things that run commands: list them only for tokens you trust with every command. The same goes
    for `op`, `datapack` and `test`, and for plugin commands that run others, such as `sudo`.
  * `tellraw`, `dialog` and `team` (with a prefix in front of names in the chat) can show players a text that runs a
    command when they click on it, with the player's own permissions, so with an operator's if one clicks.

* `created-tokens`: other limits for the tokens that its tokens create through `/auth/tokens`.
  * `max`: how many can be in use that go back to the same token, 100 by default and at most 5000.
  * `rate-limit`: each has a bucket for itself, and at most 4 streams of each kind (all of them together 32). This is the highest limit
    that one can get, and what it gets if nothing lower was asked for with `rate_limit`. So no created token can
    use up the requests of another one, or of the token that creates them. Without this setting, all share one bucket.
  * `allowed-ips`: where they may connect from, *instead of* the policy's `allowed-ips`. With the example, only one machine can create
    tokens, and those can be used from anywhere that `security.yaml` allows.

A mistake in one of these settings, or a setting that doesn't exist, makes `policies.yaml` invalid.

### Rate limits

Token buckets from `security.yaml`, each applied once per request. `per-ip` (an IPv6 /64 counts
as one address) comes first and covers every request, unknown endpoints included; `/pickup`
has `pickup` in addition. `per-token` applies after the signature check, so nobody can use up
another token's requests; a policy can set its own (above). A throttled request has no side effect and can be retried.

Every answer to a request that got as far as `per-token`, a 429 too, says how much of that is left: `X-RateLimit-Limit` (the burst),
`X-RateLimit-Remaining` (requests that could be sent right now) and `X-RateLimit-Reset` (seconds until it is the whole burst again).
Without a limit the headers are missing.

Without a rate limit, a token can still get a 429: the server remembers the nonces of the last 5 to 10 minutes, at least
50,000 (1,000,000 with 2 GB of memory). When there is no room left, a token with more than its share of them has to wait.

---

## Endpoints

| Endpoint | Node | Response fields | HungerBridgePy |
|---|---|---|---|
| `GET /ping` | `server.ping` | `server_time` (epoch ms) | `isOk()`, `getServerTime()`, `getPing()` |
| `GET /auth/check` | — | `token_id`, `policy_id`, `permissions` (effective), `expiry` (unix s, 0 = never), `allowed_ips` (null = no limit), `rate_limit` (`burst`, `rps`), `allowed_commands` (null = all), `usage`, `created_tokens` (null without `tokens.create`) | `getTokenInfo()` |
| `POST /auth/tokens` | `tokens.create` | `token_id`, `token_secret`, `permissions`, `expiry` (unix s, 0 = never) | `createToken(permissions, expires_in=None, name=None, rate_limit=None, request_id=None)` |
| `GET /auth/tokens` | `tokens.list` | `tokens`: `token_id`, `name`, `created_by`, `created_at`, `expiry` (unix s), `status` (`active`/`revoked`/`expired`), `permissions`, `rate_limit`, `usage` | `listTokens()` |
| `POST /auth/tokens/update` | `tokens.create` | `token`: like in `GET /auth/tokens` | `updateToken(token_id, permissions=None, expires_in=None, name=None, rate_limit=None)` |
| `POST /auth/tokens/rotate` | `tokens.rotate` | `token_id`, `token_secret`, `permissions`, `expiry`, `also_ended`, `previous_secret_until` | `rotateToken(token_id=None, overlap=None)` |
| `POST /auth/tokens/revoke` | `tokens.revoke` | `changed`, `token_id`, `also_ended` | `revokeToken(token_id)` |
| `POST /auth/tokens/remove` | `tokens.revoke` | `changed`, `token_id`, `also_ended` | `removeToken(token_id)` |
| `GET /server/meta` | `server.meta` | `platform` (`paper`/`folia`/`fabric`/`neoforge`), `minecraft_version`, `bridge_version`, `port`, `protocol_version`, `auth_versions` | `getServerMeta()`, `getPlatform()`, `getMinecraftVersion()`, `getBridgeVersion()` |
| `GET /server/status` | `server.status.basic` | `tps`, `tps_1m`, `tps_5m`, `tps_15m`, `mspt`, `players_online`, `players_max`, `players` (names, capped by `players.max-list`), `heap_used_bytes`, `heap_committed_bytes`, `heap_max_bytes`, `process_used_bytes`, `uptime_ms` | `getStatus()` |
| `POST /server/run` | `server.run` | `output` (feedback lines) | `runCommand(command, show_console=False)` |
| `POST /server/log` | `server.log` | `message` (as logged, after normalization) | `log(message, level, thread, logger, normalize)` |
| `POST /server/stop` | `server.stop` | `stopped` | `stopServer()` |
| `GET /server/stream` | `server.stream` | SSE, see below | `streamLogs()`, `openStream()` |
| `GET /server/events` | `events.read` | SSE, see below | `streamEvents()`, `openEventStream()` |
| `GET /players/list` | `players.list` | `count` (online), `max` (slots), `players` (names, capped by `players.max-list`) | `getPlayers()`, `getPlayerCount()`, `getMaxPlayers()`, `getPlayerStats()` |
| `GET /players/info?player=` | `players.info.basic` | `name`, `uuid`, `online`, `op`, `whitelisted`, `ban`, and while online `gamemode`, `world`, `x`, `y`, `z`, `health`, `food`, `level`, `ping_ms` | `getPlayerInfo(player)` |
| `POST /players/kick` | `players.kick` | `changed`, `player` | `kickPlayer(player, reason)` |
| `POST /players/ban` | `players.ban` | `changed`, `player`, `expires` | `banPlayer(player, reason, duration)` |
| `POST /players/pardon` | `players.ban` | `changed`, `player` | `pardonPlayer(player)` |
| `GET /players/whitelist` | `players.whitelist.read` | `enabled`, `players` (`name`, `uuid`) | `getWhitelist()` |
| `POST /players/whitelist` | `players.whitelist` | `changed`, `player` | `whitelistAdd(player)`, `whitelistRemove(player)`, `setWhitelist(enabled)` |
| `POST /players/message` | `players.message` | `changed`, `player` | `messagePlayer(player, message)` |
| `GET /players/hidden` | `players.hidden` | `players` (`name`, `uuid`) | `getHiddenPlayers()` |
| `POST /players/hidden` | `players.hide` | `changed`, `player` | `hidePlayer(player, uuid=None)`, `showPlayer(player)` |
| `GET /world/tps` | `world.tps` | `tps`, `tps_1m`, `tps_5m`, `tps_15m` | `getTPS(window)`, `getTPSStats()` |
| `GET /world/mspt` | `world.mspt` | `mspt` | `getMSPT()` |
| `GET /world/time` | `world.time` | `time` (tick of day 0–23999), `full_time`, `day`, `server_time` (epoch s) | `getWorldTime()`, `getWorldTimeInfo()` |
| `GET /world/weather` | `world.weather` | `weather`: `clear`/`rain`/`thunder`/`unknown` | `getWorldWeather()` |
| `GET /world/chunks` | `world.chunks` | `total`, `world`, `world_nether`, `world_the_end` (+ every other world by name) | `getLoadedChunks()` |
| `GET /world/entities` | `world.entities` | same keys | `getLoadedEntities()` |
| `GET /system/uptime` | `system.uptime` | `uptime_ms` | `getUptime()` |
| `GET /system/cpu` | `system.cpu` | `cpu_load` (process, 0–1), `processors` | `getCPUStats()` |
| `GET /system/memory` | `system.memory` | `heap_*_bytes`, `nonheap_*_bytes` (`nonheap_max_bytes` null when unbounded), `jvm_*_bytes`, `process_used_bytes`, `process_virtual_bytes` (Linux; 0 elsewhere) | `getMemoryStats(unit)` |
| `GET /system/gc` | `system.gc` | `gc_type`, `gc_count`, `gc_time_ms`, `last_gc_pause_ms`, `avg_gc_pause_ms` | `getGCStats()` |
| `GET /system/threads` | `system.threads` | `current`, `peak`, `daemon` | `getThreadStats()` |
| `GET /system/network` | `system.network` | `bytes_in_per_sec`, `bytes_out_per_sec`, `total_bytes_in`, `total_bytes_out` (Linux, loopback excluded; 0 elsewhere) | `getNetworkStats()` |
| `GET /pickup/<id>?passkey=` | — | `token_id`, `token_secret` | `redeemPickup(url)`, `BridgeClient.fromPickup(url)` |

Notes: dimension keys are by environment (the overworld is always `world`); a world that
could not be sampled reports `-1`. TPS on Folia is the TPS of the region owning the
overworld spawn. Unavailable metrics report `-1` (weather: `unknown`), also when the server hangs and
doesn't answer within 2 s.

### `POST /auth/tokens`

```json
{ "permissions": ["players.list", "world.tps"], "expiry_seconds": 3600, "name": "dashboard" }
→ { "ok": true, "token_id": "3f9d0c5a7b1e4d2c8a6f0e9b7c5d3a10", "token_secret": "<64 hex>",
    "permissions": ["players.list", "world.tps"], "expiry": 1763736834 }
```

Creates a token that can never do more than the one that signed the request:

* **Permissions**: at least one, and only those that the creator has (403 `permission_not_held`). A wildcard needs
  the same wildcard or `*`, because it also grants the nodes of later versions. Unknown nodes are a 400.
* **Policy**: the creator's, with its `allowed-ips` and `allowed-commands`. The new token doesn't get the policy's permissions,
  only those that were asked for, and it loses the ones that the policy loses later. If the policy gains some, it doesn't get them.
* **Expiry**: `expiry_seconds`, 0 = never, but not after the creator's (403 `expiry_too_late`). The default is a day, or
  as long as the creator has left if that is less.
* **Limits**: the rate limit, the streams per token (16) and the room for nonces are shared between a token from the
  console and all those that began with it. With `created-tokens.rate-limit` in the policy, each has its own instead, and
  `"rate_limit": {"burst": 10, "rps": 2}` asks for a lower one than that (a higher one, or any without the setting, is a 403
  `rate_limit_too_high`). At most 100, or `created-tokens.max`, can be in use (403 `too_many_tokens`); expired and revoked ones don't count.
  `created_tokens` in `/auth/check` tells the creator how many it can create, and with which limit.
* **End**: revoking the creator or giving it a new secret (`/hb token revoke`, `rotate`, but not with an overlap) revokes them as well, because whoever
  had a leaked secret may have created some. `/hb token remove` deletes them. Each can also be revoked on its own.

If `tokens.create` is among the permissions, the new token can create others in turn, under the same rules.

`name` (optional) says what the token is for: 1–64 letters, digits, `_`, `.`, `-` and spaces. `/hb token list` and `GET /auth/tokens`
show it. It has no other effect and need not be unique.

The server chooses the id, and this answer is the only copy of the secret. It is as confidential as the answer to a pickup: don't
let it cross a network without encryption (see *Remote access* in the README). The audit log has the
creator (`token_id=`), what was asked for and the new id (`created=`), never the secret. A field other than these is a
400, so that a mistyped one isn't ignored.

**To try again safely** after a lost connection, send a `request_id` of your own (8–64 letters, digits, `_` and `-`), a new
one per token. The same request with the same `request_id` gives the same token and secret for a day, not another token. A 403
`request_id_used` means that something else in the request is different, or that the token was changed, rotated or ended since then.

### Manage tokens: `/auth/tokens/*`

```json
GET /auth/tokens
→ { "ok": true, "tokens": [ { "token_id": "3f9d0c5a…", "name": "dashboard", "created_by": "issuer", "created_at": 1763733234,
    "expiry": 1763736834, "status": "active", "permissions": ["players.list", "world.tps"],
    "rate_limit": { "burst": 10, "rps": 5 }, "usage": { "last_used": 1763733999, "requests": 42, "limited": 0 } } ] }

POST /auth/tokens/update   { "token_id": "3f9d0c5a…", "permissions": ["players.list"], "expiry_seconds": 86400 }
→ { "ok": true, "token": { "token_id": "3f9d0c5a…", … as above } }

POST /auth/tokens/rotate   { "token_id": "3f9d0c5a…", "overlap_seconds": 600 }
→ { "ok": true, "token_id": "3f9d0c5a…", "token_secret": "<64 hex>", "permissions": ["players.list", "world.tps"],
    "expiry": 1763736834, "also_ended": 0, "previous_secret_until": 1763734434 }

POST /auth/tokens/revoke   { "token_id": "3f9d0c5a…" }
POST /auth/tokens/remove   { "token_id": "3f9d0c5a…" }
→ { "ok": true, "changed": true, "token_id": "3f9d0c5a…", "also_ended": 0 }
```

A token can manage **itself and the tokens that go back to it**: those it created, those that they created, and so on. Any
other id is a 404 `token_not_found`, whether it exists or not, also for a token with `*`: a new secret for a token with more permissions would
be a way to get them. Tokens from the console, other than the one that sends the request, are managed with `/hb token`.

* **update** changes `permissions`, `expiry_seconds` (from now, 0 = never), `name` or `rate_limit`, whichever are there, under the same rules as
  for a new token. The secret stays. What the token loses, those that it created lose too. A token can't change itself.
* **rotate** gives the token a new secret. The old one stops working at once; id, permissions and expiry stay. A revoked or expired
  token can't get one (403 `token_not_active`). With `overlap_seconds` (at most a week; `/hb token rotate <id> <seconds>`) the old
  secret goes on working for that long, until `previous_secret_until`, and the tokens that go back to it stay. That is for a planned change:
  if the secret has leaked, leave it out.
* **revoke** ends the token but keeps it in the lists. `changed` is false if it was revoked already.
* **remove** also deletes it, so its clients get `invalid_credentials` instead of `token_revoked`.
* These three also end the tokens that go back to it, except for a rotate with an overlap; `also_ended` counts those that were usable.

`usage` has the time of the last request (epoch seconds, 0 = never), the number of accepted ones and that of those over the token's rate
limit. Only requests with a valid signature count. It is written to the disk once a minute, so a crash can lose the last one. A token finds its own in
`/auth/check`.

`token_id` is always required, so that nobody ends their own token by leaving it out. **A token that rotates itself** gets
its new secret in this one answer. If that is lost, only `/hb token rotate` on the console helps, or, with an overlap, the old
secret: it can rotate again as long as it works, which doesn't make it work any longer. The answer to an own `revoke` or
`remove` still arrives, and it is the last one. The audit log has the id as `target=`.

### `POST /server/run`

```json
{ "command": "seed", "show_console": false }
→ { "ok": true, "output": ["Seed: [1234567890]"] }
```

`command` has at most 32500 characters and no control characters except tab and newline. Fabric and NeoForge
write a newline to the console as it is, so `say` can add lines there that look like others; the audit log always
has the command as it was sent. **`server.run` is full control of the server**: it includes `stop` and `op`,
whatever other nodes the token has.

Runs with console permissions on the main thread (Paper/Purpur), the global region (Folia)
or the server thread (Fabric, NeoForge). The output is the command's **feedback**, captured from a
dedicated command source (Paper: `Bukkit.createCommandSender`, Fabric and NeoForge: a `CommandSource`
on the console's `CommandSourceStack`):

* `show_console: false` (default): the feedback is returned and **not** written to the
  server console.
* `show_console: true`: each feedback line is also sent to the console, exactly as the
  console's own commands print it.

Effects the game logs by itself are not feedback and are logged either way (for example the
chat broadcast of `/say`). Operators are not sent `[Server: …]` admin notices for bridge
commands.

A command that Minecraft doesn't know or that is mistyped is not an error of the API: `output` has Minecraft's
message, such as `Unknown or incomplete command`. On Folia, commands that have to wait for another region, such as
`time set`, report back after the answer, so their output is empty.

A command that did not finish within 5 s is a 504 `command_timeout`. With `reason: "not_run"` the server
never got to it and won't run it later, so it is safe to try again. With `"still_running"` it is running.
A server that is stopping runs no more commands: they are a `not_run` at once.

A token whose policy has `allowed-commands` gets a 403 with `reason: "command_not_allowed"` for
any other command.

### `/players/*`

`player` is a name (in any case) or a UUID with dashes, and `reason` and `message` are plain text of
1–256 characters. JSON in them is shown as it is, but Minecraft's clients turn `§` codes into colours. The
server writes the reason of a kick to its console, and a newline in it can add a line there that looks like others.

```json
GET /players/info?player=steve
→ { "ok": true, "name": "Steve", "uuid": "8667ba71-b85a-4004-af54-457a9734eed7", "online": true, "op": false,
    "whitelisted": true, "ban": null, "gamemode": "survival", "world": "world", "x": 12.5, "y": 64.0,
    "z": -3.1, "health": 20.0, "food": 18, "level": 7, "ping_ms": 42 }

POST /players/kick       { "player": "Steve", "reason": "Restarting soon" }
POST /players/ban        { "player": "Steve", "reason": "Spam", "duration_seconds": 86400 }
→ { "ok": true, "changed": true, "player": { "name": "Steve", "uuid": "…" }, "expires": 1763736834 }
POST /players/pardon     { "player": "Steve" }
POST /players/whitelist  { "action": "add", "player": "Steve" }      add, remove, on or off
POST /players/message    { "player": "Steve", "message": "Hello" }
POST /players/hidden     { "player": "Steve", "hidden": true }       false = show again
→ { "ok": true, "changed": true, "player": { "name": "Steve", "uuid": "…" } }
```

* `changed: false` means it was so already (banned, not banned, on the whitelist...), which is not an error.
  Banning a player who is banned already keeps the existing ban, with its reason and `expires`.
* `kick` and `message` need an online player (404 `player_not_online`). On Paper, `changed: false` for a kick means
  that a plugin cancelled it: the player is still there.
* `ban`: without `duration_seconds` the ban is permanent (`expires: 0`). `ban` in `/players/info` is null or has
  `reason`, `source`, `created` and `expires` (epoch seconds).
* **Hidden players** are named only to tokens with `players.hidden` (which `*` includes). For all others they are not in `/players/list`,
  `/server/status` and the whitelist, `/players/info` says that it doesn't know them, and `/server/events` leaves out every event about them, also a
  death that they caused. The numbers of players still count them, as Minecraft's own server list does. The console (`/server/stream`)
  and commands (`/server/run`) are Minecraft's own words, so they do name them, and so can the chat of others. Nobody is hidden at first. With a
  `uuid`, or a UUID as `player`, the server need not know the player yet. It keeps the list in `storage/hidden.json`.
* From `gamemode` on, the fields of `/players/info` are null while the player is offline. `world` is a key of `/world/chunks`.
* Names of offline players are looked up on this server only: players who joined, and its ban list and whitelist. Mojang
  is never asked. Any other name is a 404 `player_not_found`. To ban or whitelist someone who never
  joined, add their `uuid`: `{ "action": "add", "player": "Alex", "uuid": "…" }`.
* In offline mode the name is enough, and `Steve` and `steve` can be two players. If the server knows both, the exact
  name counts. A Fabric or NeoForge server behind a proxy such as Velocity is in offline mode too, while its players
  have the UUIDs of their accounts, so add the `uuid` there.
* Where the whitelist is enforced (`enforce-whitelist` in `server.properties`), turning it on and removing a player
  disconnects those who aren't on it, as the server's own command does. Paper, Purpur and Folia leave operators alone,
  Fabric and NeoForge don't, but operators can join again.
* On Paper in online mode, a player who never joined is whitelisted by UUID only, so `name` in the whitelist is null and removing them takes the UUID.

### `POST /server/log`

```json
{ "message": "example message", "level": "CUSTOMLEVEL", "thread": "CustomThread",
  "logger": "CustomLogger", "normalize": false }
→ { "ok": true, "message": "example message" }
```

| Field | Default | Rules |
|---|---|---|
| `message` | required | at most 32768 characters, no control characters except tab and newline |
| `level` | `INFO` | built-in (`INFO`, `WARN`, `ERROR`, `DEBUG`, `TRACE`) or custom: `[A-Za-z][A-Za-z0-9_]{0,31}`, upper-cased; at most 64 custom levels per server run |
| `thread` | `HungerBridge` | 1–64 characters, no control characters |
| `logger` | `HungerBridge` | 1–64 characters, no control characters |
| `normalize` | `false` | reduce the message to plain text first (below) |

Rendered as `[10:53:54] [CustomThread/CUSTOMLEVEL]: [CustomLogger] example message` in the
stream on every loader and on the Fabric console; Paper's console layout shows
`[10:53:54 CUSTOMLEVEL]: [CustomLogger] example message` and NeoForge's
`[10:53:54] [CustomThread/CUSTOMLEVEL] [CustomLogger/HUNGERBRIDGE]: example message`. Custom levels rank between INFO
and WARN, so they are always shown.

**Normalization** (`"normalize": true`), identical on every loader:

1. a JSON text component (`{"text":…}`, `[…]`, `"…"`) is flattened to its text (`text`,
   `translate` → its `fallback`, `keybind`, `selector`, then `extra`);
2. ANSI escapes, `§` formatting codes and control characters except tab and newline are removed;
3. leading chat-channel decorations are removed, repeatedly: `System chat:`, `[System]`,
   `[CHAT]`, `[Not Secure]`, `[Server]`, `[Rcon]` (rules are declared per Minecraft version
   range; all apply to every supported version);
4. if nothing is left, the original message is kept.

`"System chat: Hello"` → `"Hello"`. The response's `message` is what was logged.

### `GET /server/stream` (Server-Sent Events)

Start point: `Last-Event-ID: <epoch>.<seq>` (resume after that event) or, on a first
connect, `?history=<N>` / `?history=all` (replay the N newest events; default 0; needs signature version 2). The server
keeps the last 1000 events, or fewer when they are large (8 Mi characters in total). A message or
stack trace longer than 32768 characters is cut, with a note of how much is missing.

```
retry: 2000

id: 9f1c2b7a.41
event: log
data: {"seq":41,"time":1763650434123,"level":"INFO","thread":"Server thread","logger":"net.minecraft.server.MinecraftServer","message":"Steve joined the game","line":"[10:53:54] [Server thread/INFO]: Steve joined the game"}

event: ready
data: {"epoch":"9f1c2b7a","seq":41,"replayed":1,"gap":false}

: keepalive
```

| `log` field | Meaning |
|---|---|
| `seq` | position in this server run's event sequence (strictly increasing from 1) |
| `time` | epoch milliseconds |
| `level`, `thread`, `logger` | as logged (Minecraft's own loggers are `net.minecraft.*`) |
| `message` | the message as logged (passkeys redacted) |
| `throwable` | stack trace text, only when the event has one |
| `line` | canonical plain-text rendering: `[HH:mm:ss] [thread/LEVEL]: [logger] message` (logger omitted for Minecraft's own loggers), stack trace on following lines, ANSI/`§` codes removed, server time zone |

* Replayed events come first, then exactly one `ready` event, then live events. Every event
  is delivered once and in order; there is no overlap between replay and live events.
* `epoch` changes when the server restarts. A `Last-Event-ID` from another epoch replays
  everything still buffered. `gap: true` means events after the resume point are no longer
  buffered and were lost.
* A client that falls 1024 events behind is disconnected (not silently thinned); it
  reconnects with `Last-Event-ID` and gets exactly what it missed.
* The connection is closed when the token is revoked, rotated or expires, loses
  `server.stream`, or its address is no longer allowed (checked for every event and keepalive),
  and when a client does not read for 30 s.
* Keepalive comments every 15 s; clients should treat ~45 s of silence as a dead connection.
* Malformed `history` or `Last-Event-ID` values are a 400.

```python
for event in client.streamLogs(history=50):          # reconnects and resumes by default
    print(event.level, event.logger, event.message)
```

### `GET /server/events` (Server-Sent Events)

What happens in the game, as typed events. It works like `/server/stream`: the same start points
(`Last-Event-ID`, `?history=`), the same `ready` event and keepalives, the last 1000 events are kept, and the same rules
for slow clients and revoked tokens. The SSE field `event` is the type.

`?types=player_join,player_leave` selects types; without it the stream has every type the token may see.
Both parameters need signature version 2.

```
id: 9f1c2b7a.12
event: player_join
data: {"seq":12,"time":1763650434123,"type":"player_join","player":{"name":"Steve","uuid":"8667ba71-…"},"online":3}
```

| Type | Fields besides `seq`, `time` (epoch ms) and `type` | When |
|---|---|---|
| `server_started` | `platform`, `minecraft_version` | Minecraft has started |
| `server_stopping` | `reason`: `api` (`/server/stop`) or `unknown` | the server begins to stop; the stream ends right after |
| `player_join` | `player`, `online` (players including this one) | |
| `player_leave` | `player`, `online` (without this one), `reason`: `quit`, `kick`, `ban`, `timeout` or `unknown` (connection error) | |
| `player_chat` | `player`, `message` as typed | needs `events.chat`; not for `/say`, `/me` and `/msg` |
| `player_death` | `player`, `message` (in English, null if there is none), `killer` (a player or null) | |
| `player_advancement` | `player`, `advancement` (id), `title` (in English) | an advancement was completed; recipes are left out |
| `tps_alert` | `state`: `degraded` or `recovered`, `tps_1m` (-1 = the server doesn't answer), `threshold` | `tps_1m` was below `events.tps-alert-threshold` (`config.yaml`, default 15) three times in a row, 10 s apart; or again at least 1 above it |
| `command_executed` | `token_id`, `command` (passkeys redacted) | needs `events.audit`; a token runs a command through `/server/run` |
| `player_action` | `token_id`, `action` (`kick`, `ban`, `pardon`, `whitelist_add`, `whitelist_remove`, `whitelist_on`, `whitelist_off`, `message`, `hide`, `show`), `player` (null for `on`/`off`), `changed` | needs `events.audit`; a token used `/players/*` |

`player` and `killer` are `{"name", "uuid"}`. Asking for a type the token has no permission for is a 403, and for one
that doesn't exist a 400. More types may be added: ignore those you don't know. `replayed` in `ready` counts what
was sent, so other types can account for gaps in `seq`; only `gap: true` means that events were lost.

```python
for event in client.streamEvents(["player_join", "player_leave"]):
    print(event.type, event.data["player"]["name"])
```

## Removed in protocol v2

`silent` on `/server/run`; `force` on `/server/stop`; camelCase `tokenId`/`policyId` on
`/auth/check`; `used_bytes`, `total_bytes`, `free_bytes`, `max_bytes` on `/system/memory`;
the text-line SSE format and `:history-end`; the legacy permission names `server.info`,
`player.list`, `world.read`, `ping`. See [docs/migrating-to-5.md](docs/migrating-to-5.md).
