"""Boot a real Minecraft server with a HungerBridge jar and verify it end to end.

    python ci/boot_test.py --loader paper --minecraft 26.3 --jar build/libs/HungerBridge-5-alpha.1.jar \
        --java "$JAVA_HOME_25_X64/bin/java" --hungerbridgepy ../HungerBridgePy

Steps: download the server (Paper/Folia: PaperMC Fill API, Purpur: Purpur API, Fabric:
Fabric meta, NeoForge: its installer), install the jar into plugins/ or mods/, accept the EULA, start the server and
wait for "Done", then over the real server console:

1. create a token with ``hb token create``, redeem the printed pickup and check the platform
   and versions in ``/server/meta``;
2. ``runCommand("seed", False)``: the feedback must NOT appear in the console output;
3. ``runCommand("seed", show_console=True)``: the feedback must appear;
4. ``log(level="CUSTOMLEVEL", thread="CustomThread", logger="CustomLogger")``: the console
   line has the loader's layout with ``[CustomLogger]``;
5. ``locate structure minecraft:ancient_city``: no "No starting jigsaw" error, i.e. the
   world's data packs (structure templates) are still loaded with HungerBridge enabled;
6. a command block running ``hb token create`` must not create a token (/hb is console only);
   and neither must a scheduled data pack function, which runs as the server itself, not even
   when a command block runs the same line at that moment;
7. Fabric and NeoForge: ``reload`` re-reads the configuration and keeps ``/hb`` working;
8. create a second token and run HungerBridgePy's live suite (tests/test_live.py) against
   the server, which also checks streaming, resume, normalization and errors;
9. stop the server with the ``stop`` console command;
10. start it again with the port taken: the Minecraft server runs, without the API.

Requires only the standard library plus an installed HungerBridgePy. Exit code 0 = pass.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
import xml.etree.ElementTree
from pathlib import Path

USER_AGENT = "HungerBridge-CI-boot-test/1.0 (+https://github.com/HungerNet/HungerBridge)"
PICKUP = re.compile(r"(/pickup/[0-9a-f-]+\?passkey=[0-9a-f]+)")
ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")
DEFAULT_PORT = 1913
MOD_LOADERS = ("fabric", "neoforge")
NEOFORGE_MAVEN = "https://maven.neoforged.net/releases/net/neoforged/neoforge"


def getJson(url: str):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def download(url: str, target: Path) -> None:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=300) as response, open(target, "wb") as out:
        shutil.copyfileobj(response, out)


def serverJarUrl(loader: str, minecraft: str) -> str:
    if loader in ("paper", "folia"):
        build = getJson(f"https://fill.papermc.io/v3/projects/{loader}/versions/{minecraft}/builds/latest")
        return build["downloads"]["server:default"]["url"]
    if loader == "purpur":
        return f"https://api.purpurmc.org/v2/purpur/{minecraft}/latest/download"
    if loader == "fabric":
        fabric_loader = next(v["loader"]["version"] for v in getJson(f"https://meta.fabricmc.net/v2/versions/loader/{minecraft}")
                             if v["loader"].get("stable", True))
        installer = next(v["version"] for v in getJson("https://meta.fabricmc.net/v2/versions/installer") if v.get("stable"))
        return f"https://meta.fabricmc.net/v2/versions/loader/{minecraft}/{fabric_loader}/{installer}/server/jar"
    raise SystemExit(f"unknown loader {loader}")


def neoForgeVersion(minecraft: str) -> str:
    """The newest NeoForge for ``minecraft``: a stable build if there is one, else the newest beta.

    NeoForge versions are the Minecraft version plus a build number: 21.11.x for 1.21.11 (no
    leading "1."), 26.1.2.x for 26.1.2 and 26.3.0.x for 26.3.
    """
    prefix = minecraft[2:] if minecraft.startswith("1.") else minecraft if minecraft.count(".") == 2 else minecraft + ".0"
    request = urllib.request.Request(f"{NEOFORGE_MAVEN}/maven-metadata.xml", headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        versions = [v.text for v in xml.etree.ElementTree.parse(response).iter("version")]
    builds = [(match.group(2) is None, int(match.group(1)), version) for version in versions
              if (match := re.fullmatch(re.escape(prefix) + r"\.(\d+)(-beta)?", version))]
    if not builds:
        raise SystemExit(f"NeoForge has no build for Minecraft {minecraft}")
    return max(builds)[2]


def installServer(loader: str, minecraft: str, loader_version: str, workdir: Path, java: str) -> list:
    """Put the server into ``workdir`` and return the java arguments that launch it."""
    if loader != "neoforge":
        download(serverJarUrl(loader, minecraft), workdir / "server.jar")
        return ["-jar", "server.jar"]
    version = loader_version or neoForgeVersion(minecraft)
    print(f"NeoForge {version}", flush=True)
    download(f"{NEOFORGE_MAVEN}/{version}/neoforge-{version}-installer.jar", workdir / "installer.jar")
    with open(workdir / "installer.log", "w") as log:
        subprocess.run([java, "-jar", "installer.jar", "--installServer", "."], cwd=workdir, check=True,
                       stdout=log, stderr=subprocess.STDOUT)
    arguments = "win_args.txt" if os.name == "nt" else "unix_args.txt"
    return [f"@libraries/net/neoforged/neoforge/{version}/{arguments}"]   # what run.sh / run.bat use


class Server:
    """The server process; stdout is mirrored to console.log and kept in memory."""

    def __init__(self, workdir: Path, java: str, memory: str, launch: list, port: int, log: str = "console.log"):
        self.workdir = workdir
        self.port = port
        self.lines: list = []
        self.log = open(workdir / log, "w", encoding="utf-8")
        self.process = subprocess.Popen([java, f"-Xmx{memory}", *launch, "nogui"], cwd=workdir,
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding="utf-8", errors="replace", bufsize=1)
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self):
        for line in self.process.stdout:
            clean = ANSI.sub("", line.rstrip("\n"))
            self.lines.append(clean)
            self.log.write(clean + "\n")
            self.log.flush()

    def send(self, command: str) -> None:
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def mark(self) -> int:
        return len(self.lines)

    def since(self, mark: int) -> list:
        return self.lines[mark:]

    def waitFor(self, pattern, timeout: float, mark: int = 0):
        regex = re.compile(pattern)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            for line in self.lines[mark:]:
                found = regex.search(line)
                if found:
                    return found
            if self.process.poll() is not None:
                raise SystemExit(f"server exited with {self.process.returncode}")
            time.sleep(0.25)
        raise SystemExit(f"timed out after {timeout}s waiting for {pattern!r}")

    def stop(self, timeout: float = 90) -> None:
        if self.process.poll() is None:
            self.send("stop")
            try:
                self.process.wait(timeout)
            except subprocess.TimeoutExpired:
                self.process.kill()
        self.log.close()


def createPickup(server: Server, token_id: str) -> str:
    mark = server.mark()
    server.send(f"hb token create {token_id} admin")
    return f"http://127.0.0.1:{server.port}" + server.waitFor(PICKUP.pattern, 30, mark).group(1)


def check(condition: bool, message: str) -> None:
    print(("PASS " if condition else "FAIL ") + message, flush=True)
    if not condition:
        raise SystemExit(1)


def consoleChecks(server: Server, loader: str, minecraft: str) -> None:
    from hungerbridge import PROTOCOL_VERSION, BridgeClient

    client = BridgeClient.fromPickup(createPickup(server, "ci-boot"))

    meta = client.getServerMeta()
    check(meta["platform"] == expectedPlatform(loader) and meta["minecraft_version"] == minecraft
          and meta["bridge_version"] not in (None, "", "unknown") and meta["protocol_version"] == PROTOCOL_VERSION,
          f"server metadata ({meta})")

    mark = server.mark()
    output = client.runCommand("seed", False)
    time.sleep(3)
    check(output.startswith("Seed: ["), f"runCommand returns the feedback ({output!r})")
    leaked = [line for line in server.since(mark) if "Seed: [" in line]
    check(not leaked, f"show_console=False keeps the feedback off the console ({leaked})")

    mark = server.mark()
    client.runCommand("seed", show_console=True)
    server.waitFor(r"Seed: \[", 15, mark)
    check(True, "show_console=True echoes the feedback to the console")

    for command, mistake in (("seed extra", "Incorrect argument for command"), ("no-such-command", "Unknown or incomplete command")):
        output = client.runCommand(command)
        check(output.startswith(mistake) and output.endswith(command + "<--[HERE]"), f"a mistake is answered like on the console ({output!r})")

    marker = f"boot-{uuid.uuid4().hex[:8]}"
    mark = server.mark()
    client.log(message=f"{marker} example message", level="CUSTOMLEVEL", thread="CustomThread", logger="CustomLogger")
    if loader == "fabric":   # vanilla layout: [HH:mm:ss] [thread/LEVEL]: message
        pattern = rf"^\[\d\d:\d\d:\d\d\] \[CustomThread/CUSTOMLEVEL\]: \[CustomLogger\] {marker} example message$"
    elif loader == "neoforge":   # [HH:mm:ss] [thread/LEVEL] [logger/marker]: message
        pattern = rf"^\[\d\d:\d\d:\d\d\] \[CustomThread/CUSTOMLEVEL\] \[CustomLogger/HUNGERBRIDGE\]: {marker} example message$"
    else:                    # Paper layout: [HH:mm:ss LEVEL]: [logger] message
        pattern = rf"^\[\d\d:\d\d:\d\d CUSTOMLEVEL\]: \[CustomLogger\] {marker} example message$"
    line = server.waitFor(pattern, 15, mark).group(0)
    check(True, f"custom logger line on the console: {line}")
    client.close()


def portTakenChecks(workdir: Path, args, launch: list) -> None:
    """Without its port HungerBridge gives up, but the Minecraft server keeps running (#34)."""
    with socket.socket() as other:
        other.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        other.bind(("127.0.0.1", args.port))
        other.listen()
        server = Server(workdir, args.java, args.memory, launch, args.port, "console-port-taken.log")
        try:
            server.waitFor(r"Done \(", args.boot_timeout)
            server.waitFor(rf"The HTTP API is off: Can't listen on 127\.0\.0\.1:{args.port} .*config\.yaml", 60)
            mark = server.mark()
            server.send("say still here")
            server.waitFor(r"still here", 30, mark)
            check(not any("Exception" in line and "hungerbridge" in line.lower() for line in server.lines), "a taken port is one message")
        finally:
            server.stop()
        check(server.process.returncode == 0, "and the server runs without the API, until it's stopped")


def expectedPlatform(loader: str) -> str:
    return {"purpur": "paper"}.get(loader, loader)


def reloadChecks(server: Server) -> None:
    """Vanilla's /reload replaces the whole command tree, so the mod must add /hb to the new one."""
    mark = server.mark()
    server.send("reload")
    server.waitFor(r"Reloaded configuration", 60, mark)
    mark = server.mark()
    server.send("hb token list")
    server.waitFor(r"Tokens \(\d+\)", 15, mark)
    check(True, "/reload re-reads the configuration and /hb still works")


def consoleOnlyChecks(server: Server) -> None:
    """/hb is console only: a command block (operator level 2, no entity) must not mint a token.

    Regression test for issue #7: Fabric used to gate /hb on ``getEntity() == null``, which a
    command block passes.
    """
    def run(command: str, expect: str) -> None:
        # Folia loads force-loaded chunks asynchronously: retry while the position is not loaded yet.
        deadline = time.monotonic() + 60
        while True:
            mark = server.mark()
            server.send(command)
            found = server.waitFor(f"{expect}|That position is not loaded", 30, mark)
            if "not loaded" not in found.group(0):
                return
            if time.monotonic() > deadline:
                raise SystemExit(f"position never loaded for {command!r}")
            time.sleep(1)

    # Two command blocks next to one redstone block: the one under test, and a control that
    # prints a marker, which proves command blocks run on this server (only then is the
    # result conclusive). The marker is read from the console because Folia has no /data.
    marker = f"cmdblock-ran-{uuid.uuid4().hex[:8]}"
    run("forceload add 0 0", r"force loaded|already|Marked")
    run('setblock 0 100 0 minecraft:command_block{Command:"hb token create ci-cmdblock admin"} replace',
        r"Changed the block at 0, 100, 0")
    run(f'setblock 1 101 0 minecraft:command_block{{Command:"say {marker}"}} replace',
        r"Changed the block at 1, 101, 0")
    mark = server.mark()
    run("setblock 0 101 0 minecraft:redstone_block replace", r"Changed the block at 0, 101, 0")
    deadline = time.monotonic() + 20
    while not any(marker in line for line in server.since(mark)) and time.monotonic() < deadline:
        time.sleep(0.5)
    if any(marker in line for line in server.since(mark)):
        check(True, "command blocks run on this server (control block printed its marker)")
    else:   # Folia: still make sure nothing was minted, but the result proves less
        print("SKIP command blocks do not run on this server, so the next check is not conclusive", flush=True)
    time.sleep(1)
    mark = server.mark()
    server.send("hb token list")
    server.waitFor(r"Tokens \(\d+\)", 15, mark)
    time.sleep(1)
    minted = [line for line in server.since(mark) if "ci-cmdblock" in line]
    check(not minted, f"a command block cannot create tokens with /hb ({minted})")


FUNCTION_TOKEN = "ci-function"


def writeDataPack(workdir: Path) -> None:
    """Functions for functionChecks. The macro is parsed when it runs, i.e. when /hb exists."""
    pack = workdir / "world" / "datapacks" / "hbci"
    functions = pack / "data" / "hbci" / "function"
    functions.mkdir(parents=True, exist_ok=True)
    (pack / "pack.mcmeta").write_text(json.dumps(
        {"pack": {"description": "HungerBridge boot test", "pack_format": 94, "min_format": 94, "max_format": 9999}}))
    (functions / "macro.mcfunction").write_text("$hb token create $(id) admin\n")
    (functions / "mint.mcfunction").write_text(f'say function-ran\nfunction hbci:macro {{id:"{FUNCTION_TOKEN}"}}\n')
    # The blocks run a tick after they were placed, in this order, and the function a second later.
    # The one with /hb must be the last command before the function, or the check proves nothing.
    (functions / "both.mcfunction").write_text(
        'setblock 6 100 0 minecraft:command_block{Command:"say block-ran",auto:1b} replace\n'
        f'setblock 4 100 0 minecraft:command_block{{Command:"hb token create {FUNCTION_TOKEN} admin",auto:1b}} replace\n'
        "schedule function hbci:mint 20t\n")


def functionChecks(server: Server) -> None:
    """/hb is console only, also for scheduled functions, whose sender is the console on Paper.

    Paper tells what is typed on the console from what a function runs by an event for the former.
    Command blocks cause the same event, which used to let a function run the line of a block.
    """
    def minted(function: str, expect: tuple) -> list:
        mark = server.mark()
        server.send(f"schedule function hbci:{function} 1t")
        time.sleep(4)
        if not all(any(text in line for line in server.since(mark)) for text in expect):
            return None
        mark = server.mark()
        server.send("hb token list")
        server.waitFor(r"Tokens \(\d+\)", 15, mark)
        time.sleep(1)
        return [line for line in server.since(mark) if FUNCTION_TOKEN in line]

    tokens = minted("mint", ("function-ran",))
    if tokens is None:   # Folia has no functions
        print("SKIP functions do not run on this server", flush=True)
        return
    check(not tokens, f"a data pack function cannot create tokens with /hb ({tokens})")
    tokens = minted("both", ("block-ran", "function-ran"))
    check(tokens == [], f"nor can it with the help of a command block ({tokens})")


def gameDataChecks(server: Server) -> None:
    """The world's data packs must still be loaded once HungerBridge is enabled.

    A data-pack reload with the wrong pack list empties the server's resource manager: worldgen
    registries survive, but structure templates, loot tables, recipes and tags are gone, and
    ``locate structure ancient_city`` logs "No starting jigsaw minecraft:city_anchor found".
    """
    mark = server.mark()
    server.send("locate structure minecraft:ancient_city")
    result = server.waitFor(r"The nearest minecraft:ancient_city is at|Could not find a structure", 180, mark).group(0)
    broken = [line for line in server.since(mark) if "No starting jigsaw" in line or "Missing template" in line]
    detail = f"{len(broken)} errors, first: {broken[0]}" if broken else "no errors"
    check(not broken, f"structure templates are loaded ({result!r}; {detail})")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--loader", required=True, choices=["paper", "purpur", "folia", "fabric", "neoforge"])
    parser.add_argument("--minecraft", required=True)
    parser.add_argument("--loader-version", help="NeoForge version to test (default: the newest for --minecraft)")
    parser.add_argument("--jar", required=True, type=Path, help="the HungerBridge jar to test")
    parser.add_argument("--java", default="java")
    parser.add_argument("--memory", default="2G")
    parser.add_argument("--workdir", type=Path, default=Path("boot-server"))
    parser.add_argument("--hungerbridgepy", type=Path, required=True, help="HungerBridgePy checkout (for tests/test_live.py)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT,
                        help="HungerBridge port; the Minecraft port moves along, so several tests can run at once")
    parser.add_argument("--boot-timeout", type=float, default=600)
    args = parser.parse_args()
    # Console lines quoted in results contain symbols (▲, ✔) a Windows console code page cannot encode.
    sys.stdout.reconfigure(errors="replace")

    workdir = args.workdir.resolve()
    workdir.mkdir(parents=True, exist_ok=True)
    launch = installServer(args.loader, args.minecraft, args.loader_version, workdir, args.java)
    (workdir / "eula.txt").write_text("eula=true\n")
    # offline mode for a headless test, so only listen on localhost
    (workdir / "server.properties").write_text(
        "server-ip=127.0.0.1\nonline-mode=false\nspawn-protection=0\nview-distance=4\nsimulation-distance=4\n"
        f"enable-command-block=true\nserver-port={25565 + args.port - DEFAULT_PORT}\n")
    writeDataPack(workdir)
    plugin = args.loader not in MOD_LOADERS
    target = workdir / ("plugins" if plugin else "mods")
    target.mkdir(exist_ok=True)
    shutil.copy(args.jar, target / args.jar.name)
    config = workdir / ("plugins/HungerBridge" if plugin else "config/HungerBridge")
    config.mkdir(parents=True, exist_ok=True)
    (config / "policies.yaml").write_text('policies:\n  - id: admin\n    permissions: ["*"]\n')
    if args.port != DEFAULT_PORT:
        (config / "config.yaml").write_text(f"port: {args.port}\n")

    server = Server(workdir, args.java, args.memory, launch, args.port)
    try:
        server.waitFor(r"Done \(", args.boot_timeout)
        server.waitFor(rf"HTTP API listening on 127\.0\.0\.1:{args.port}\b", 60)
        consoleChecks(server, args.loader, args.minecraft)
        gameDataChecks(server)
        consoleOnlyChecks(server)
        functionChecks(server)
        if not plugin:
            reloadChecks(server)
        env = dict(os.environ, HB_PICKUP_URL=createPickup(server, "ci-live"), HB_EXPECT_MC=args.minecraft,
                   HB_EXPECT_PLATFORM=expectedPlatform(args.loader),
                   HB_OPENAPI=str(Path(__file__).resolve().parent.parent / "api" / "openapi.yaml"))
        result = subprocess.run([sys.executable, "-m", "pytest", "-q", "-m", "live", "tests/test_live.py"],
                                cwd=args.hungerbridgepy, env=env)
        check(result.returncode == 0, "HungerBridgePy live suite")
    finally:
        server.stop()
    portTakenChecks(workdir, args, launch)
    return 0


if __name__ == "__main__":
    sys.exit(main())
