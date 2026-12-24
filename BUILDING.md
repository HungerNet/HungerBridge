# Building and validating HungerBridge

HungerBridge ships **one jar** for Paper, Purpur, Folia, Fabric and NeoForge on every supported
Minecraft version (1.21.11, 26.1.2, 26.2, 26.3, 26.4, 26.4.1).

## Layout

```
common/                 loader-independent core + tests
  http/        endpoint handlers (protocol v2)
  stream/      LogEvent, LogDistributor (ring, epoch/seq, subscriptions), StreamConnection
  log/         BridgeLogger (Log4j, all loaders), LineFormat, MessageNormalizer, PlatformLogAppender
  message/     BridgeMessage: the /hb output model rendered by each loader
paper/                  Paper/Purpur/Folia plugin (CapturingSender via Bukkit.createCommandSender,
                        PaperMessages, PlatformScheduler for Folia) + plugin.yml
vanilla/src/main/java   Minecraft code without a loader, compiled into every Fabric and NeoForge runtime
                        (VanillaBridge, VanillaCommandExecutor, CapturingCommandSource, /hb, TickStats)
fabric/
  fabric.mod.json       root Fabric mod "hungerbridge" (no code; nests the runtimes below)
  src/main/java         Fabric code shared by every runtime (HungerBridgeFabric,
                        MinecraftServerMixin, ...)
  variant.gradle        shared build setup of a runtime
  mc1_21/               runtime for Minecraft 1.21.11 (obfuscated; remapped to intermediary)
  mc26/                 runtime for Minecraft 26.1.2 - 26.4.x (Mojang names), incl. CommandsMixin
                        and MinecraftVersionMixinPlugin (per-version mixin gating)
neoforge/
  neoforge.mods.toml    root NeoForge mod "hungerbridge" (no code; nests the runtime below)
  src/main              runtime for every supported Minecraft version (events only, no mixins)
api/openapi.yaml        the HTTP API for programs, compared with the code and real responses by tests
autogen/HungerBridge/   config templates bundled into the jar; copied only when missing
ci/                     boot_test.py (real servers), publish_modrinth.py (releases)
```

## How one jar serves every loader and version

```
HungerBridge-<version>.jar
├── com/hungerbridge/common/**, com/hungerbridge/libs/** shared core, SnakeYAML (relocated)
├── com/hungerbridge/paper/**, plugin.yml                Paper / Purpur / Folia
├── fabric.mod.json, hungerbridge-icon.png               Fabric container mod "hungerbridge"
├── META-INF/jars/
│   ├── hungerbridge-mc1_21.jar   Fabric runtime, depends on minecraft ~1.21.11
│   └── hungerbridge-mc26.jar     Fabric runtime, depends on minecraft >=26.1.2 <26.5
├── META-INF/neoforge.mods.toml                          NeoForge container mod "hungerbridge"
└── META-INF/jarjar/
    ├── metadata.json             tells NeoForge which jars are nested
    └── hungerbridge-neoforge.jar NeoForge runtime, all supported Minecraft versions
```

* **Paper family**: reads `plugin.yml` and loads the top-level classes; it never looks at the
  Fabric files. The plugin is compiled once against the **oldest** supported Paper API
  (`api-version: '1.21.11'`): newer Paper stays binary compatible with older API, not the
  reverse (Adventure 5 in Paper 26.2+ changed method erasures). The manifest declares
  `paperweight-mappings-namespace: mojang`, so Paper does not remap the plugin.
* **Fabric**: the root `fabric.mod.json` nests one jar per Minecraft *era* (a range whose
  compiled code is identical). Nested mods load only "if possible", so Fabric Loader loads
  exactly the runtime whose `minecraft` dependency matches and skips the others. The root
  mod requires `hungerbridge_runtime` (provided by every runtime), so an unsupported
  Minecraft version fails at startup with Loader's "Incompatible mods" message instead of
  loading silently. Runtimes contain only Fabric code; they use `common` from the root jar
  (all Fabric mods share one class loader). Production Fabric never remaps mods, so the
  intermediary-named 1.21.11 classes and the Mojang-named 26.x classes coexist safely: only
  the selected runtime is ever on the class path.
* **NeoForge**: the root `META-INF/neoforge.mods.toml` declares the mod and the supported
  Minecraft and NeoForge versions, and `META-INF/jarjar/` nests its runtime. NeoForge runs every
  version in Mojang names, so one runtime, compiled against the **oldest** supported NeoForge
  (`hungerbridge.neoforgeVersion`), covers them all; the few methods Minecraft changed since are
  looked up by name. On an unsupported version the server stops with "Mod hungerbridge requires
  minecraft …".
* **What may go into the root jar**: only `common`, Paper and libraries. Minecraft code
  (`vanilla/`) is compiled per runtime under the same class names, so it must stay in the nested
  jars. NeoForge mods are Java modules, and two modules with the same package stop the server
  from starting, so bundled libraries are relocated to `com.hungerbridge.libs`
  (`sharedClasses` in `build.gradle`).
* The root `fabric.mod.json`'s `jars` list and `minecraft` ranges are generated from the
  runtimes at build time (`build.gradle`, task `universalJar`).

All bytecode is Java 21, so the jar loads on Java 21 (Minecraft 1.21.11) and Java 25 (26.x).

## Requirements

* JDK 25 to run Gradle (wrapper 9.9.0) and to compile `fabric:mc26` (it reads Minecraft 26's
  class files); JDK 21 for everything else. Gradle must find both JDKs (standard locations,
  or `-Dorg.gradle.java.installations.paths=<jdk21>,<jdk25>`; CI uses
  `-Dorg.gradle.java.installations.fromEnv=JAVA_HOME_21_X64,JAVA_HOME_25_X64`).
* About 3 GB of Gradle heap (two Loom projects and NeoForge in one build; set in `gradle.properties`).
* On Windows, keep the checkout out of OneDrive if it locks `build/` files.

## Building

```bash
./gradlew build                          # tests + build/libs/HungerBridge-<version>.jar + target.json
./gradlew universalJar                   # just the jar
./gradlew :common:test -Phb.commonOnly   # unit + in-process HTTP tests, without Minecraft
```

`-Phb.commonOnly` configures only `:common` (no Minecraft download, no Loom); CI uses it for
the unit and protocol jobs. `build/libs/target.json` holds the release metadata
(`loaders`, `game_versions` from `hungerbridge.minecraftVersions` in `gradle.properties`).

## CI

`.github/workflows/build-and-release.yml`:

| Job | What it runs |
|---|---|
| `test` | `./gradlew :common:test -Phb.commonOnly` |
| `protocol` | starts `./gradlew :common:standaloneBridge` (the real HTTP stack with a fake game), runs HungerBridgePy's unit tests and its live suite against it |
| `build` | `./gradlew build`; uploads the universal jar with `target.json` |
| `boot` | the **same jar** on Paper, Purpur, Folia, Fabric and NeoForge (the newest build, stable if there is one) for every supported Minecraft version: `ci/boot_test.py` downloads the real server, installs the jar, boots it and checks the console and the full live suite (below). Folia 26.4.x is skipped until Folia publishes it |
| `publish` | on push to `main` (or started by hand there) with `run: true` in `version.yaml`: `ci/publish_modrinth.py` publishes one Modrinth version listing all loaders and game versions (needs the `MODRINTH_TOKEN` secret; an existing version number is skipped) and creates the GitHub release with the jar (an existing one is left as it is) |

`protocol` and `boot` test against HungerBridgePy's `main`. For a change that spans both
repositories, give both branches the same name: the pull request then uses that client branch.
Merge the HungerBridgePy one first, because the release run on `main` uses its `main`.

Actions are pinned to commits and the publish job installs hash-checked packages
(`ci/requirements-publish.txt`). A new SnakeYAML version also needs its SHA-256 in `build.gradle`.
The workflow *Update Gradle wrapper* updates the wrapper and its checksums.

## Runtime validation

`ci/boot_test.py` is the acceptance test for a server, and runs locally too:

```bash
pip install -e ../HungerBridgePy
python ci/boot_test.py --loader fabric --minecraft 26.3 \
    --jar build/libs/HungerBridge-<version>.jar \
    --java /path/to/jdk25/bin/java --hungerbridgepy ../HungerBridgePy
```

`--port <n>` moves the HungerBridge and Minecraft ports, so several servers can be tested at
once (each with its own `--workdir`); `--loader-version` picks a specific NeoForge build.

On the real server console it verifies that `runCommand("seed", False)` keeps the feedback
off the console, that `show_console=True` echoes it, and that
`log(level="CUSTOMLEVEL", thread="CustomThread", logger="CustomLogger")` produces the
loader's console line with `[CustomLogger]`. Then it runs HungerBridgePy's live suite
(`tests/test_live.py`): authentication (replay, clock skew, tampering), every endpoint,
command feedback, suppression observed through the stream, custom loggers, normalization,
stream resume after a disconnect, player management, error handling and rate limiting. With
`HB_OPENAPI`, which the boot test sets, every response and stream event must match `api/openapi.yaml` exactly.

Without a Minecraft server, use the standalone bridge:

```bash
./gradlew :common:standaloneBridge -Phb.commonOnly -Phb.standalone.port=19130   # prints PICKUP_URL=...
HB_PICKUP_URL=... HB_EXPECT_PLATFORM=standalone HB_OPENAPI=../HungerBridge/api/openapi.yaml pytest -m live tests/test_live.py   # in HungerBridgePy
```

## Adding an endpoint or an event

1. Write the handler and add it to `BridgeServer#handlers`; a new permission node goes into `Permissions.KNOWN`.
2. Describe it in `api/openapi.yaml` and `ENDPOINTS.md`. `ApiSpecTest` fails until both match the code.
3. Add the client method and a case in `tests/test_live.py` to HungerBridgePy. The live suite fails for an endpoint in
   the spec that no test calls.

A new event type goes into `GameEvent.Type`, the spec's `x-events` and the table in `ENDPOINTS.md`, and is published
from `paper/PaperEventListener`, the Fabric mixins and `HungerBridgeNeoForge`.

## Adding a Minecraft version

1. Add it to `hungerbridge.minecraftVersions` (`gradle.properties`) and to the `boot`
   matrix in the workflow.
2. **Paper**: nothing, as long as the Paper API keeps binary compatibility (the boot job
   checks). `api-version` stays the oldest supported version.
3. **Fabric**, same era (the existing runtime's classes still link and its mixin targets
   exist): widen the runtime's `minecraft` range in
   `fabric/<runtime>/src/main/resources/fabric.mod.json` (the root mod picks it up). If a
   mixin target only exists from (or until) the new version, gate it in
   `MinecraftVersionMixinPlugin`; for other API differences use the runtime's `FabricCompat`.
4. **Fabric**, new era (compiled code differs, e.g. a mapping or signature change): copy
   `fabric/mc26` to `fabric/<new>` with its own Minecraft version, `FabricCompat` and
   non-overlapping `minecraft` range, and `include("fabric:<new>")` in
   `settings.gradle.kts`. The root jar nests it automatically.
5. **NeoForge**: widen `hungerbridge.neoforgeMinecraftRange` (`gradle.properties`). If the boot
   test fails with `NoSuchMethodError` or similar, look the changed method up by name, as
   `HungerBridgeNeoForge#dayTime` does. NeoForge builds for a new version start as betas.
6. Build and run the boot matrix; mixin failures only show up at runtime.
