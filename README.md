# HungerBridge

HungerBridge is a server-side **Paper / Purpur / Folia** plugin and **Fabric** / **NeoForge**
mod that exposes a small, authenticated HTTP API for running console commands (with their output), writing
to the server log, streaming the console and game events (joins, chat, deaths, low TPS and more),
managing players, and reading server, world and JVM metrics, without RCON.

* Download: **[Modrinth](https://modrinth.com/project/hungerbridge)**. The same jar is attached to the
  [GitHub releases](https://github.com/HungerNet/HungerBridge/releases).
* Python client: [HungerBridgePy](https://github.com/HungerNet/HungerBridgePy) (`pip install hungerbridge`).
* API reference: [ENDPOINTS.md](ENDPOINTS.md) (protocol v2). Upgrading from 4.x:
  [docs/migrating-to-5.md](docs/migrating-to-5.md).

## Supported platforms

| Minecraft | Paper / Purpur | Folia | Fabric (Loader ≥ 0.19.2, no Fabric API needed) | NeoForge | Java |
|---|---|---|---|---|---|
| 1.21.11 | ✅ | ✅ | ✅ | ✅ (≥ 21.11.42) | 21+ |
| 26.1.2 | ✅ | ✅ | ✅ | ✅ | 25+ |
| 26.2 | ✅ | ✅ (Folia beta) | ✅ | ✅ | 25+ |
| 26.3 | ✅ | ✅ (Folia alpha) | ✅ | ✅ | 25+ |
| 26.4, 26.4.1 | ✅ | ⏳ | ✅ | ✅ (NeoForge beta) | 25+ |

**One jar for everything**: the same `HungerBridge-<version>.jar` goes into `plugins/` on
Paper, Purpur and Folia (the threading model is detected at runtime) and into `mods/` on
Fabric and NeoForge (the loader picks the matching runtime inside it). Every cell is
boot-tested in CI on a real server with that one jar (see [BUILDING.md](BUILDING.md#ci));
⏳ = Folia has not published that version yet. Forge is not supported.

## Quick start

1. Download the jar from Modrinth (the same file for every loader and version), put it into
   `plugins/` (Paper/Purpur/Folia) or `mods/` (Fabric/NeoForge) and start the server. Configuration
   is generated in `plugins/HungerBridge/` or `config/HungerBridge/`.
2. Add a policy to `policies.yaml` if the shipped read-only `default` policy is not enough,
   then run `/hb reload`:

   ```yaml
   policies:
     - id: admin
       default-expiry: 0
       permissions: ["*"]
   ```

3. From the **server console**: `/hb token create my-bot admin`

   ```text
   HungerBridge » Token created
     ✔ my-bot uses policy admin
     • Pickup URL  /pickup/<uuid>?passkey=<hex>
     ▲ The pickup URL works once and expires in 5 minutes
   ```

4. Redeem it from your client:

   ```python
   from hungerbridge import BridgeClient

   client = BridgeClient.fromPickup("http://127.0.0.1:1913/pickup/<uuid>?passkey=<hex>")
   print(client.runCommand("list"))                  # output is returned, not printed on the console
   client.log("backup done", level="BACKUP", logger="NightlyBot")
   print(client.getStatus()["tps"])
   for event in client.streamEvents(["player_join", "player_leave"]):
       print(event.type, event.player)
   ```

   Later runs use the token directly:
   `BridgeClient("http://127.0.0.1:1913", token_id="my-bot", token_secret="<64 hex>")`.

### Tokens for other programs

A client whose policy has the permission `tokens.create` can create tokens for others, without the server console:

```yaml
policies:
  - id: issuer
    permissions: ["tokens.create", "tokens.list", "tokens.rotate", "tokens.revoke", "players.list", "world.tps"]
```

```python
from datetime import timedelta

token = client.createToken(["players.list"], timedelta(hours=1), name="dashboard")
dashboard = BridgeClient(client.base, token_id=token.token_id, token_secret=token.token_secret)
client.listTokens()                                # what it created
new = client.rotateToken(token.token_id)           # a new secret
client.revokeToken(token.token_id)                 # or removeToken()
client.rotateToken()                               # a new secret for client itself: store client.credentials
```

A new token never gets more than its creator has: only permissions from the creator's own, the same policy limits, no later expiry
and a shared rate limit (or one of its own, if the policy has `created-tokens.rate-limit`). It stops working when its creator is revoked, rotated or removed. `/hb token list` shows who created which. Through the API, a token can manage
only itself and the tokens that go back to it; the others are managed on the console. Details:
ENDPOINTS.md → *POST /auth/tokens* and *Manage tokens*. HungerBridgePy has tutorials for
[creating](https://github.com/HungerNet/HungerBridgePy/blob/main/docs/tutorials/internals/13-tokens-for-other-programs.md) and
[managing](https://github.com/HungerNet/HungerBridgePy/blob/main/docs/tutorials/internals/14-managing-tokens.md) tokens.

### From CalagoAPI (Calagopus panel)

The `calagoapi-minecraft` extension of [CalagoAPI](https://github.com/HungerNet/CalagoAPI)
combines the panel API with HungerBridge (through HungerBridgePy):

```python
server = panel.minecraft.getServer('abc123', bridge_url='http://10.0.0.5:1913')
server.installBridge(minecraft_version='1.21.11', loader='paper')   # from Modrinth
server.createBridgeToken()          # runs /hb token create on the console and redeems the pickup
print(server.sendCommand('list'))
```

## Console output

HungerBridge writes its own messages as the `HungerBridge` logger, so every loader shows
`[HungerBridge] …` (NeoForge: `[HungerBridge/HUNGERBRIDGE]: …`). Log lines written through the API carry the caller's level, thread and
logger. On Fabric (vanilla console layout):

```text
[10:53:54] [Server thread/INFO]: [HungerBridge] HTTP API listening on 127.0.0.1:1913 (protocol v2, 38 endpoints)
[10:53:54] [CustomThread/CUSTOMLEVEL]: [CustomLogger] example message
```

Paper prints the same messages in its own layout (`[10:53:54 CUSTOMLEVEL]: [CustomLogger] example message`),
and so does NeoForge (`[10:53:54] [CustomThread/CUSTOMLEVEL] [CustomLogger/HUNGERBRIDGE]: example message`).
The log stream (`GET /server/stream`) uses the first format on every loader.

`/hb` output uses one visual language on all loaders: a `HungerBridge »` header, then
`✔` success, `•` key/value details, `▲` warnings, `✖` errors and `›` usage lines. It reads
the same without colours (Fabric's dedicated console prints plain text).

## Configuration

`config.yaml`

```yaml
port: 1913
bind-address: 127.0.0.1   # the API is not encrypted; see "Remote access"
debug: false              # HMAC diagnostics in the log (level HBDEBUG); never in production
players:
  max-list: 50            # cap on names returned by /players/list and /server/status
events:
  tps-alert-threshold: 15 # tps_alert event when the 1-minute TPS is lower; 0 = never
```

`security.yaml` — `skew-seconds` (timestamp window, default 300), `rate-limits` (`per-ip`,
`per-token`, `pickup` token buckets), `ips` (`whitelist`/`blacklist`, CIDR supported;
default: localhost only), `trusted-proxies` with `client-ip-header` (see *Remote access*) and
`min-auth-version`. A mistake in `ips` or the proxy settings, or a setting that doesn't exist or is there twice,
makes the file invalid. A server started with an invalid `security.yaml` refuses every API request until the file is
fixed and `/hb reload` is run, because a wrong guess could let everyone in. After a mistake in `rate-limits` the
default applies, and the log says so.

`policies.yaml` — named permission sets (see ENDPOINTS.md → *Permission nodes*). Nodes no
endpoint checks are reported in the log at load time. Only policies in this file exist, and
`default-expiry` must be a number of seconds. `server.run` is full control of the server; `server.*` includes neither it nor `server.stop`,
and `players.*` doesn't include kicking, banning, the whitelist or messages, but it does include where a player is (`players.info`; `players.info.basic` leaves that out).
`tokens.create` lets a token create others that can do no more than itself, and `tokens.list`, `tokens.rotate` and `tokens.revoke` let it
manage them; `tokens.*` includes only `tokens.list`.
A policy can also limit its tokens to certain addresses (`allowed-ips`), requests per second (`rate-limit`) and
commands (`allowed-commands`), and give those that they create other limits (`created-tokens`), see ENDPOINTS.md → *Limits of a policy*. A mistake in one of them, a setting that doesn't
exist, or a setting or policy that is there twice makes the file invalid: at startup no policy exists then, and
`/hb reload` changes nothing.

`/hb reload` re-reads all three files, or changes nothing if one of them is invalid; `port` and `bind-address` changes need a restart
(the log says so). Runtime files are created only when missing, edits are never
overwritten. Secrets live in `storage/` (`master.key`, `tokens.json`, `pickups.json`,
`sessions.json`, `sessions.journal`, `usage.json`, `hidden.json`, owner-only permissions where supported). They are read when the server starts, so
change tokens with `/hb token`, not in the files. **Delete `storage/` when you copy a server's folder for another server**:
otherwise the tokens of each work on both.

The audit log, `logs/<date>.audit.log`, has every request with a valid token and every pickup: the token
(`token_id=`), what the client sent (`params={…}`) and, for `/players/*`, whom it was about (`player=`, `uuid=`,
`changed=`) or, for `/auth/tokens`, which token it created (`created=`) or changed (`target=`). Of all others it has the first few per address and minute, then `unlisted_requests=` says how many more
there were. They have a `token_id=` too if that token signed them but is revoked, expired, over its limit or not
allowed at that address. An id that nobody proved is a `claimed_id=`.

## Remote access

The API speaks plain HTTP. Anyone on the network path can read command output, the console and
a token's secret while it is picked up, created or rotated through the API. Keep `bind-address: 127.0.0.1` and use a VPN, an SSH tunnel
or a reverse proxy with TLS on the same machine, for example Caddy:

```
bridge.example.com {
    reverse_proxy 127.0.0.1:1913 {
        flush_interval -1
    }
}
```

or nginx (inside a `server` block with TLS):

```nginx
location / {
    proxy_pass http://127.0.0.1:1913;
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_buffering off;
    proxy_read_timeout 1h;
}
```

**Behind a proxy, set `trusted-proxies` in `security.yaml`.** Otherwise every client counts as
127.0.0.1 and passes the default IP filter:

```yaml
trusted-proxies: [127.0.0.1, "::1"]
ips:
  mode: whitelist
  list: [127.0.0.1, "::1", 203.0.113.7]
```

A token's permissions decide which endpoints it may use. If the proxy is to block some as well, block everything that
begins with their path: `/server/run/` is the same endpoint as `/server/run`.

If you do bind to another address, let a firewall admit only your clients. The IP filter needs a
complete request to look at, so on its own it does not stop connections that never finish one. At most 1024
connections can be open at once, which leaves Minecraft enough files to save its worlds with, but while somebody holds
them all, nobody else can use the API. `-Djdk.httpserver.maxConnections=…` before `-jar` in the start command
changes the number.

## Console commands (console only)

```
/hb help
/hb reload
/hb token list
/hb token create <id> <policy> [expirySeconds]
/hb token rotate <id>      (new secret, printed as a new single-use pickup URL)
/hb token revoke <id>
/hb token remove <id>
```

`rotate` and `revoke` also revoke the tokens that this one created through the API, and `remove` deletes them.

`/hb` is short for `/hungerbridge`. "Console" means typed on the server console or sent through RCON:
players, command blocks, data pack functions and other plugins can't use it.

## Building

See [BUILDING.md](BUILDING.md). Changes: [CHANGELOG.md](CHANGELOG.md). Ideas for later:
[docs/design](docs/design/README.md).

## License

[GPL-3.0](LICENSE)
