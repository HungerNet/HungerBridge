# Changelog

## 5-beta.2: a public API for many people

### Fixed
* **A token stayed when nobody used its pickup link in time.** `/hb token create` makes the token at once, but only its link expired
  after 5 minutes. The token was active, nobody had its secret, and its id was taken until `/hb token remove`. It goes together with its link now, also if
  the server restarts in between or the connection breaks during the pickup. A token that was in use before `/hb token rotate` stays.
* `/hb token create` with a taken id says how to rotate or remove the token that has it.

### Added
* **`created-tokens` in a policy**, for the tokens that its tokens create through the API: how many there can be (`max`, up to 5000 instead of 100),
  a rate limit that each has for itself (`rate-limit`), and other addresses than for their creator (`allowed-ips`). With `rate_limit`, a
  new token can get a lower limit than the policy's.
* **A new secret with an overlap**: `overlap_seconds` in `/auth/tokens/rotate`, or `/hb token rotate <id> <seconds>`. The old secret works that much longer,
  and the tokens that the token created stay.
* **`POST /auth/tokens/update`** changes the permissions, expiry, name or rate limit of a created token. Its secret stays.
* **`request_id`** in `POST /auth/tokens`: sent again after a lost connection, the request gives the same token, not another one.
* **Hidden players**: `POST /players/hidden` hides a player from every token without the new permission `players.hidden`. See ENDPOINTS.md
  for what that covers, and what it can't.
* **Smaller permissions**: `server.status.basic` (without the players' names), `players.info.basic` (without the place) and `players.whitelist.read`.
  The nodes they are a part of include them.
* **Usage**: when a token was last used, how many requests it sent and how many were over its limit, in `/auth/check`, `GET /auth/tokens` and `/hb token list`.
* `X-RateLimit-Limit`, `-Remaining` and `-Reset` tell a client how much of its limit is left.

### Before updating
* Unused tokens from older versions stay, because nobody knows whether they were picked up: remove them with `/hb token remove`.
* Don't go back to an older version while a policy has `created-tokens`: it is an unknown setting there, so no policy would count.
* A policy with `"*"` includes the new permissions, so its tokens see hidden players.
* A 403 for a token without `server.status`, `players.info` or `players.whitelist` names the smaller node now.

## 5-beta.1: tokens through the API

### Added
* **`POST /auth/tokens` creates tokens through the API**, for a token with the new permission `tokens.create`. The new one can never
  do more than its creator: it gets only permissions that the creator has, the limits of the same policy, no later expiry
  and a share of the same rate limit. It ends when its creator is revoked, rotated or removed. See ENDPOINTS.md.
* **`GET /auth/tokens`, `POST /auth/tokens/rotate`, `/revoke` and `/remove` manage them**, with the new permissions `tokens.list`,
  `tokens.rotate` and `tokens.revoke` (also for `/remove`). A token can manage itself and those that go back to it. Any other is a 404,
  also for `*`, because a new secret for a token with more permissions would be a way to get them.
* `/hb token list` shows which token created another, and as what, and `rotate`, `revoke` and `remove` say how many ended with it.

### Before updating
* A policy with `"*"` includes the new permissions. `tokens.*` includes only `tokens.list`.
* Don't go back to an older version while tokens created this way are in use: it doesn't know their restrictions, so they
  would get every permission of their policy, and revoking the creator would not end them.

## 5-alpha.12: security fixes

### Security
* **Anyone who could reach the API could keep Minecraft from saving its worlds.** The server had no limit for open
  connections, and the IP filter can't refuse one that sends nothing. Each takes one of the files the process may open:
  where that is 4096, as on many Linux systems, 4000 connections opened within two seconds were enough. Until they were
  closed, Minecraft got `Too many open files`, and the log grew by 20 MB per second. At most 1024 connections can be
  open at once now. By default, only programs on the same machine can reach the API; see *Remote access* in the README.
* **During `/hb reload`, a token could do what neither the old nor the new files allow.** Every check read the policies
  anew, so a request could pass one of them with the old and the next one with the new version. If a policy had
  `allowed-commands` before and `allowed-ips` after, `op` could go through. A request is judged by one version now, and
  by the new one if the reload comes before the end of its body.
* **With the rate limit of tokens switched off or very high, a token could fill the memory and the disk.** Every
  request is remembered for 5 to 10 minutes, so that nobody can send it again, and nothing limited how many. In a test,
  one token took 80 MB of memory and 17 MB of disk space in a minute. They can take up about an eighth of the memory now
  (at least 50,000 and at most 1,000,000 requests). After that, a token that has used up its share gets a 429 until
  older ones are forgotten, and the others go on working. The default limits never get there.
* Smaller ones:
  * After its jar was replaced while the server was running, HungerBridge gave no answers any more, and every request
    left a connection that was never closed. The same went for other errors of that kind. They are a 500 now.
  * With `trusted-proxies`, whoever sends requests from a proxy's address could keep a CPU core busy for half a minute
    with one long `X-Forwarded-For`, also without a token. Clients behind nginx, Caddy, HAProxy or Varnish could not.
  * On Paper, Purpur and Folia, a newline in a command that failed could add a line to the console that looks like others.
  * `/server/events` went on repeating older chat messages after its token had lost the permission for them.

### Fixed
* **On Paper, Purpur and Folia, a mistyped command was a 500 `internal_error`**, and so was one that failed, such as
  `give` for a player who is not online. An unknown one had an empty output. All have Minecraft's message as output now,
  as on Fabric and NeoForge.
* The log line about a 500 names the causes as well.

## 5-alpha.11: security fixes

### Security
* **Anyone who could reach the API could block it.** A connection that sends requests and never reads the answers
  kept a thread for as long as it stayed open, also without a token and from an address that the IP filter refuses.
  There are 512 threads, so as many connections were enough. A request that takes longer than a minute is ended
  now; streams keep their own limits.
* **Anyone who could reach the API could fill the server's console.** Every request whose connection broke before the
  answer was sent added an error line. Broken connections are not reported any more.
* **A token could hide whom it acted on from the audit log**: by sending 16 other fields first, or a second
  `player` in the query. Every parameter is listed now, and entries of `/players/*` say who the player was
  (`player=`, `uuid=`) and whether something changed.
* **Requests of a revoked token looked like anybody's.** Refused requests that a token signed (revoked, expired,
  over its limit, address not allowed by its policy) had only a `claimed_id=`, among those that anybody can send.
  They have a `token_id=` and the reason now, and are listed apart.
* **A mistake could switch a limit off without a word.** In `rate-limits`, a negative or very large number meant "no
  limit", and a mistyped name was ignored. In `security.yaml` and `policies.yaml`, the last of two settings or
  policies with the same name counted, so an older `ips:` further down could replace the one above. A token whose
  policy had been removed kept its own permissions, but none of the policy's limits.
* **Recorded requests could use up a token's rate limit.** Whoever saw one signed request on its way could repeat it to
  lock the token out. A repeated request no longer counts.
* Long query strings were decoded and sorted before the signature was checked, which could take a second of CPU
  time each. A query has at most 4096 characters and 64 parameters now.
* `/server/run` accepted control characters, which Minecraft writes to the console as they are: a command could change
  what an administrator sees in the terminal. Except tab and newline they are a 400 now.
* **Fabric and NeoForge: a command could run while the server was stopping**, outside the server thread and next to the
  saving of the worlds. It is refused now, with `reason: "not_run"`.
* **In offline mode, `/players/*` could reach the wrong player**: `Steve` when `steve` was meant and both exist, or
  the other way round. That includes private messages. The exact name counts now, also when that player is offline.
* **A clock that was ahead for a while made old requests valid again.** Used nonces were forgotten by the clock alone.
  Once it was corrected, whoever had recorded a request of the last minutes could send it a second time.
* Smaller ones:
  * With `trusted-proxies`, a request whose `client-ip-header` had no address in it, such as `,`, counted as the
    proxy itself. It is refused now.
  * A link-local address (`fe80::…`) in an IP filter never matched, not even in a blacklist.
  * A stream took over the new secret if its token was rotated at the moment it connected, and sent what it had begun to
    replay after its token was revoked.
  * `/pickup-anything/<id>` redeemed a pickup link too, which a proxy's rules for `/pickup/` don't cover.
  * All answers have `Cache-Control: no-store`; only streams had it.

### Changed
* A setting or policy that is there twice makes `security.yaml` or `policies.yaml` invalid, like one that doesn't
  exist. In `config.yaml` it is only reported. **Check your files before updating**; the log says what is there twice.
* `port` must be a whole number from 0 to 65535. A larger one could be taken for another port.
* `changed` is `false` when a plugin on Paper keeps a player online who was to be kicked.

### Fixed
* On Paper, turning an enforced whitelist on or removing a player from it also disconnected operators who
  aren't on it. They may join without being on it, and Paper's own command leaves them alone.
* An error in the code that reports a game event could reach Minecraft on Fabric and NeoForge. It is logged now.
* A player whose name was just being written to `usercache.json` was not found.
* With `skew-seconds` over 300, a clock that was ahead when the server started made it refuse every request until that
  time had come, also after the clock was corrected. Now this ends after `skew-seconds`.

## 5-alpha.10: game events and player management

### Added
* **Game events**: `GET /server/events` streams joins, leaves, chat, deaths, advancements, server start and
  stop, low TPS, and what tokens do, on every loader. It resumes like the log stream. `events.read` grants it;
  chat needs `events.chat` too, and what tokens do `events.audit`.
* **Player management**: `/players/info`, `kick`, `ban`, `pardon`, `whitelist` and `message`. A moderation bot no longer
  needs `server.run`. `players.*` still only reads: the other nodes must be listed by name.
* **Limits per policy** in `policies.yaml`: `allowed-ips`, `rate-limit` and `allowed-commands`. `/auth/check` reports them.
* **`GET /server/status`** returns TPS, tick time, players and memory in one request.
* `api/openapi.yaml` describes the API for programs. Tests compare it with the code, with `ENDPOINTS.md` and with what
  real servers answer.

### Changed
* **`policies.yaml` must not have settings HungerBridge doesn't know**, so that a mistyped limit isn't silently ignored.
  Check the settings of your policies before updating; the log names the first one it finds. A file with a mistake
  leaves every token without permissions at startup, and `/hb reload` keeps the previous policies.
* The Fabric and NeoForge mods state their license as GPL-3.0, like `LICENSE`. They said MIT by mistake.

### Fixed
* **A command that timed out could still run later** on Fabric, NeoForge and Folia, so a client that tried again ran it
  twice. It never runs now if the 504 says `reason: "not_run"`; `"still_running"` means that it had begun.
* **A server that hangs looked empty.** Fabric and NeoForge reported 0 players, chunks and entities, and every loader
  `clear` weather. They report `-1` and `unknown` now.
* `/world/chunks` and `/world/entities` left out modded and custom dimensions, except in the total.
* `/hb token rotate` and `revoke` left older pickup links working, and `remove` kept the token's name taken while
  its pickup link was unused.
* `/hb token list` showed expired tokens as active.
* `/world/tps` on Paper waits for the server thread once instead of four times.

## 5-alpha.9: security fixes

### Security
* **Requests without a valid token could use up a small server's memory.** Their bodies, up to 1 MiB, were
  parsed before the signature was checked, and a list of 500,000 numbers takes far more memory than its
  text. On a server with 2 GB, the requests that the default rate limit admits were enough to stop it.
  Bodies have at most 256 KiB, 64 values and 8 levels now.
* **A mistake in `security.yaml` could switch the IP filter off.** After a syntax error the default filter
  applied, which admits everyone behind a proxy on the same machine. A mistyped address, a mistyped
  setting, or `trusted-proxies` or `ips.list` that is not a list was ignored, mostly without a message.
  Such a file is invalid now: at startup the API refuses every request until it is fixed and
  `/hb reload` is run, and on `/hb reload` it changes nothing.
* **Paper and Purpur: a data pack could still use `/hb`** to create tokens, by letting a command
  block run the same line just before its function. Only the console's and RCON's own commands count now.
* **An old request could be accepted a second time** after `skew-seconds` was raised, by `/hb reload` or a
  restart, if its nonce had been forgotten by then.
* The log also reports a proxy on this machine when `trusted-proxies` has entries but not its address.

### Changed
* `security.yaml` must not have settings HungerBridge doesn't know. Files created before 4-alpha.70 may still
  have some that have been ignored since, for example `rate_limits` or `skew_seconds`. Rename or remove
  them **before updating**; the log names the first one it finds.
* `ips.list` and `trusted-proxies` take IP addresses and ranges only, not host names such as `localhost`.
* A request body over 256 KiB is a 413 `request_too_large`. No valid request is that large.

## 5-alpha.8: security fixes

### Security
* **`server.*` included full control of the server.** Unlike `world.*` and `system.*`, which only read,
  it also granted `server.run` and `server.stop`. Only their own name or `*` grants them now.
* **An unsigned query string was acted on.** Signature version 1 does not cover it, so someone on the
  network path could change `?history=` of a log stream. A version 1 request with a query string is
  refused now (401 `query_not_signed`), whatever `min-auth-version` says.
* With signature version 2, the log stream read `history` from the query as it was sent, not as it was
  signed. Rewriting it as `%68istory` passed the signature check and dropped the parameter.
* **Anyone who could reach the API could switch off part of the audit log.** All requests without a valid
  token shared 20 MiB a day, which one address could use up in under four minutes. Nothing further was
  logged until midnight UTC, not even someone redeeming a pickup link for a token's secret. There is no
  daily limit any more: each minute lists a few such requests per address and says how many more there
  were (`unlisted_requests=`). Pickups are always logged, with the token's id.

### Changed
* The audit log no longer keeps the query string of requests without valid credentials.
* Policies with `server.*` whose tokens run commands or stop the server need `server.run` or `server.stop`
  as well. The log says so when such a policy is loaded.
* `?history=` of `/server/stream` needs signature version 2, and so HungerBridgePy 2-dev.3 or
  newer. Everything else works with existing clients.

## 5-alpha.7: security hardening

Fixes from a security audit of the whole code base. **Read "Changed" before updating.**

### Security
* **A policy that nobody configured**: when `policies.yaml` had no `moderator` policy, or was
  invalid, a built-in one that includes `server.run` applied. Only policies in the file exist now.
  An invalid file at startup means no permissions; on `/hb reload` it changes nothing.
* **Tokens that never expired**: `/hb token rotate` made an expired token valid forever, and so did
  a `default-expiry` that is not a number (`30d`). Expired tokens can't be rotated, and such a policy
  needs an explicit expiry.
* **Unauthenticated requests could stop the API or fill the disk.** Requests must arrive within
  10 seconds, a busy server refuses connections instead of blocking, bodies are only read when
  all credentials are there, unknown endpoints are rate limited, and the audit log summarizes
  refused requests.
* **Anyone could use up a token's rate limit** by sending its id. The limit now applies after the
  signature check.
* **Streams outlived their token.** They end when it is revoked, rotated or expires, loses the
  permission, or its address is no longer allowed. A client that stops reading no longer keeps a
  thread, and a token can have 16 streams.
* **Large log messages could exhaust the server's memory** through the stream's buffer. It is limited
  by size, and messages are cut at 32768 characters.
* **Audit log**: entries could be forged with line breaks, a command that mentioned a word such as
  `cookie` was redacted completely, and requests refused by the IP filter were missing. Streams are
  logged when they open, ids that were only claimed are `claimed_id`, the files are private, and the
  server log says when auditing fails.
* **Paper, Purpur and Folia: a data pack could use `/hb`.** Scheduled, tick and load functions run as
  the console there, so a function macro could create, rotate, revoke or remove tokens (the pickup link
  itself was only printed on the console). `/hb` must now be typed on the console or sent through RCON.
  Fabric and NeoForge were only affected with `function-permission-level=4`.
* **Reverse proxies**: with `trusted-proxies`, the IP filter, rate limits and audit log use the
  client's address. The log warns when a local proxy is used without it.
* `/server/log` with `normalize` let escaped control characters through to the console, and took
  seconds for a crafted message.
* Signature version 2 covers the query string (`X-Auth-Version: 2`, `min-auth-version`).
* A pickup's passkey can be sent as a header (`X-Pickup-Passkey`).
* Secrets are written atomically and are never readable by others, not even briefly. A revocation that
  can't be saved is reported, and a damaged `master.key` is refused.
* Paths with percent escapes, such as `/ping%3Fx`, are no longer accepted as an endpoint.
* The log warns when the API listens on a network address without encryption.
* CI: only the publish job can write to the repository, actions and packages are pinned by hash, and
  the Gradle and SnakeYAML downloads are verified.

### Changed
* Tokens of the policy `moderator` lose their permissions unless `policies.yaml` defines it.
* `/hb reload` applies all files or none, and `skew-seconds` no longer needs a restart.
* On Paper, other plugins can no longer run `/hb` through `Bukkit.dispatchCommand`.
* `/server/run` accepts at most 32500 characters, `/server/log` 32768; token ids and nonces 128.
* The JVM property `sun.net.httpserver.maxReqTime` is set to 10 unless it is already set. It applies to
  every plugin that uses the JDK's HTTP server.

## 5-alpha.6

### Fixed
* **Fabric and NeoForge: the Minecraft server crashed at startup when the port was taken**, for
  example by a second server on the same machine ([#34](https://github.com/HungerNet/HungerBridge/issues/34)).
  The same happened with an invalid `config.yaml`, `port` or `bind-address`. The server now starts
  without the API, and the log says what to change. On Paper, Purpur and Folia, which kept running
  already, that message replaces a stack trace.

## 5-alpha.5: NeoForge

### Added
* **NeoForge support** on Minecraft 1.21.11 (NeoForge 21.11.42 or newer), 26.1.2, 26.2, 26.3, 26.4
  and 26.4.1, in the same universal jar: put `HungerBridge-<version>.jar` into `mods/`. API,
  configuration (`config/HungerBridge/`) and `/hb` are the same as on Fabric; `/server/meta`
  reports the platform `neoforge`. Only dedicated servers are supported. NeoForge for 26.4 and
  26.4.1 is still in beta.

### Changed
* The bundled SnakeYAML is relocated to `com.hungerbridge.libs.snakeyaml`. Under its original
  name, a NeoForge server did not start when another mod also bundled SnakeYAML. On Paper,
  HungerBridge now always uses its own copy instead of the server's.
* Fabric and NeoForge share their Minecraft code (`vanilla/`); no change in behaviour on Fabric.
* CI boot-tests the universal jar on NeoForge for every supported version, and now also checks
  `/server/meta` on every loader and `/reload` on Fabric and NeoForge.

### Security
* **Fabric: a command block could mint tokens with `/hb`** ([#7](https://github.com/HungerNet/HungerBridge/issues/7)).
  The command was "console only" by checking that the source had no entity, which a command
  block also passes, so an operator of level 2 could create, rotate, revoke or remove tokens
  and reload the configuration. `/hb` and `/hungerbridge` now work the same way as on Paper:
  the command requires owner permissions (so non-operators, command blocks and functions
  cannot use it or see it in their command tree), and it then runs only for the server console
  or RCON (operator players get "can only be used from the server console"). Paper, Purpur
  and Folia were not affected. The CI boot test now checks that a command block cannot create
  a token.

### Fixed
* **Fabric 26.x unloaded every data pack at startup**, so `/locate structure ancient_city`
  logged `No starting jigsaw minecraft:city_anchor found in start pool
  minecraft:ancient_city/city_center` (and structure templates, loot tables, recipes,
  tags and functions from data packs were missing). Root cause: on its first tick HungerBridge
  called `MinecraftServer#reloadResources(List.of())` to "refresh commands"; vanilla builds
  the new resource manager from exactly the pack ids it is given, so the reload ran with no
  packs at all, not even `vanilla`. The call was never needed (the `/hb` commands are
  registered before any player joins) and is removed. The CI boot test now runs
  `locate structure minecraft:ancient_city` on every loader and version and fails on that error.

## 5-alpha.4: one universal jar

### Changed
* **One jar for every loader and Minecraft version.** `HungerBridge-<version>.jar` runs on
  Paper, Purpur, Folia and Fabric across Minecraft 1.21.11, 26.1.2, 26.2, 26.3, 26.4 and
  26.4.1, replacing the ten `HungerBridge-<loader>-<minecraft>-<version>.jar` files. The
  Fabric side nests one runtime per Minecraft era (`hungerbridge_mc1_21`, `hungerbridge_mc26`)
  and Fabric Loader loads the matching one; Paper/Purpur/Folia use the plugin at the jar's
  top level. Behaviour, protocol and configuration are unchanged. See
  [BUILDING.md](BUILDING.md#how-one-jar-serves-every-loader-and-version).
* Modrinth: each release is one version listing all loaders and game versions.
  HungerBridgePy's `findRelease` (and CalagoAPI's `installBridge`) select it unchanged.
* Build: one `./gradlew build` produces the jar (no more `HB_TARGET`); the Paper plugin no
  longer needs paperweight (it is compiled once against the oldest supported Paper API).
* Fabric on 26.4 accepts Fabric Loader 0.19.2+ like every other version (the 26.4 jar
  required 0.20.1 only because it was built against it).

### Added
* Minecraft 26.4.1 (Paper, Purpur, Fabric) and Purpur 26.4, all boot-tested.

## 5-alpha.1: protocol v2

Breaking release; see [docs/migrating-to-5.md](docs/migrating-to-5.md). Clients:
HungerBridgePy 2, calagoapi-minecraft 2.

### Fixed
* **`show_console=false` never suppressed command output** (`runCommand("text", false)` still
  printed on the console, most visibly on Fabric 26.x). Root cause: output was captured by
  listening to the console log while the command ran *as the console*, so it had to be printed
  to be captured, and the flag was never read. Feedback is now captured natively from a
  dedicated command source (Fabric `CommandSource`, Paper `Bukkit.createCommandSender`) and
  echoed to the console only with `show_console: true`. Same behaviour on Paper, Purpur, Folia
  and Fabric. Log scraping (`CommandCapture`) is gone, so output no longer contains unrelated
  lines logged during the command.
* `/server/run` timeouts were reported as success with empty output; now HTTP 504 `command_timeout`.
* Stream: a line logged while a client connected could arrive twice and before the history;
  slow clients silently lost lines; a literal `\n` in a message became a line break;
  reconnecting clients dropped or duplicated repeated lines. Replaced by the v2 stream below.
* The `thread` argument of `/server/log` was the logger name on Paper and the thread name on
  Fabric; custom level names were unvalidated (unbounded Log4j level registry).
* `/hb` success lines were never styled; `/hb` without arguments differed between loaders;
  `/hb tokens` only worked on Paper.
* `/hb reload` ignored `players.max-list`.

### Added
* `/server/log`: `logger` (rendered `[logger] message`) and `normalize` (plain text from JSON
  text components, formatting codes and chat decorations such as `System chat:`).
* Stream v2: JSON `log` events (`seq`, `time`, `level`, `thread`, `logger`, `message`,
  `line`), event ids `<epoch>.<seq>`, `Last-Event-ID` resume with exact replay, `ready`
  event with `gap` detection, `history=all`, a 1000-event ring.
* One visual language for `/hb` on every loader (`HungerBridge »` header, `✔ • ▲ ✖ ›`),
  rendered with Adventure on Paper and `ChatFormatting` on Fabric; HungerBridge's own log
  lines are `[HungerBridge] …` everywhere.
* CI boot tests on real Paper, Purpur, Folia and Fabric servers (4 versions each) with
  console assertions; releases are published to Modrinth.

### Removed
* `silent` (`/server/run`), `force` (`/server/stop`), `tokenId`/`policyId` (`/auth/check`,
  now `token_id`/`policy_id`), the `/system/memory` heap aliases, legacy permission names,
  `/hb tokens`, the text-line SSE format, GitHub release assets, `STONECUTTER_ACTIVE`
  (now `HB_TARGET`), committed build output.

## 4-alpha.x — compatibility, protocol and release-readiness pass (2026-11)

### Platforms
* **Minecraft 26.3** support for Paper and Fabric (new `26.3-paper` / `26.3-fabric` targets).
* **Folia** support (1.21.11, 26.1.2, 26.2, 26.3) with the existing Paper jars:
  `folia-supported: true` and a `PlatformScheduler` abstraction (Bukkit scheduler on
  Paper/Purpur; global/region schedulers on Folia). `/server/meta` reports `folia`.
* Fabric jars no longer require **Fabric API** (it was declared but never used).
* Fabric **1.21.11** jar is compiled for Java 21 (was Java 25 bytecode → crash on Java 21).
* Paper code no longer touches server internals (NMS); world reads run on the owning thread
  with timeouts.

### Security fixes
* Per-request auth state was stored in `HttpExchange` attributes, which the JDK shares across
  all concurrent requests to the same endpoint: the ACL check could read another request's
  token (latent race), and audit-log entries recorded other requests' parameters
  (reproduced: 3971/4000 `/server/run` audit lines were wrong). State is now per request.
* HMAC verification order: timestamp → signature → nonce → revocation/expiry. Unknown tokens
  can no longer be distinguished via stale timestamps or expiry; forged requests no longer
  write the nonce cache to disk.
* Paper `/hb` is now console-only like on Fabric (token pickups print a passkey).

### Protocol (v1) — see ENDPOINTS.md
* New: `X-HungerBridge-Protocol: 1` header on every response; `protocol_version` in `/server/meta`.
* New: machine-readable `reason` on 401 (`missing_credentials`, `invalid_credentials`,
  `timestamp_out_of_range`, `nonce_replay`, `token_revoked`, `token_expired`).
* Fixed: requests were rate-limited twice (half the configured burst) and the second check
  ran after the nonce was consumed, so client retries after a 429 always failed. Now one check,
  before verification, and 429 responses carry `Retry-After`.
* Fixed: malformed bodies / wrong field types produced dropped connections; now 400. Unknown
  paths return JSON 404 (also `/ping/extra`); wrong method returns 405 + `Allow`.
* SSE: `:history-end` comment after the history (always sent, flushes headers immediately);
  lines are now `[HH:mm:ss LEVEL]: message` (as documented) with stack traces; a full server
  answers 503 instead of a broken 200; streams no longer starve other requests (the HTTP pool
  grows on demand instead of queueing behind 4 threads).
* Behaviour changes:
  * `/world/time` → `time` is now the **tick of day** (0–23999) — it used to be wall-clock
    epoch seconds by mistake; `full_time`, `day`, `server_time` added.
  * `/auth/check` → failures are 401 (was 200 with `ok:false`); `permissions` lists the
    effective permissions (token + policy, aliases expanded).
  * `/players/list` → `players` is capped by `players.max-list` (as documented); `count` is
    still the full online count.
  * `/world/chunks`, `/world/entities` on Fabric now report real per-dimension values (all
    dimensions previously collapsed into `world` and counts were 0); keys are assigned by
    environment on Paper too, independent of `level-name`.
  * `/world/tps` `tps_15m` on Fabric is a real 15-minute average (was the 5-minute value).
  * `/system/gc` → `gc_type` is the collector family (G1, ZGC, …), `last_gc_pause_ms` is the
    last collection's duration (was the largest cumulative time).
  * `/system/network` excludes the loopback interface.

### Configuration
* The shipped `policies.yaml` granted `server.info`, `player.list`, `world.read` — nodes no
  endpoint checks, so tokens from the default policy could not call anything. The template
  now grants real read-only nodes, and the three legacy names (plus `ping`) are accepted as
  aliases with a warning. Policies granting unknown nodes are reported at load time.
* `security.yaml` rate limits are parsed once at load/reload (were re-read on every request).
* `/hb token rotate` now prints a pickup URL for the new secret (rotation previously made the
  token unusable). Command errors are shown to the sender (they were only logged).

### Build / CI
* CI runs `:common:test` and a cross-language protocol job against HungerBridgePy, builds
  8 targets, and installs JDK 21 + 25 explicitly; `version.yaml` parsing accepts unquoted
  values; the wrapper workflow no longer downgrades Gradle to 8.10.2.
* Removed dead `build.gradle.kts` / `stonecutter.gradle.kts` duplicates and unused classes
  (six unregistered handlers incl. an unauthenticated-ACL `/tokens` handler, unused
  platform-bridge interfaces and providers).

### Migration notes
* Replace legacy nodes in `policies.yaml` (`server.info` → `server.meta` + `server.ping`,
  `player.list` → `players.list`, `world.read` → `world.*`). Existing files keep working.
* Clients reading `/world/time` `time` as a timestamp should use `server_time`.
* HungerBridgePy ≥ this release is recommended (older clients keep working against this
  server; they just do not use the new protocol features).
