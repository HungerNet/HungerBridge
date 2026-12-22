"""Publish the universal HungerBridge jar to Modrinth (the only release channel).

    MODRINTH_TOKEN=... python ci/publish_modrinth.py --version 5-alpha.1 --type alpha --description "Alpha 1 release" --artifacts release/

``--artifacts`` contains the jar and the ``target.json`` written by the build
(``./gradlew build`` -> ``build/libs/``): ``{"loaders": [...], "game_versions": [...]}``.
Loaders and game versions come from that metadata, never from file names. The jar becomes
ONE Modrinth version listing every loader (paper, purpur, folia, fabric, neoforge) and every supported
Minecraft version; HungerBridgePy's ``findRelease`` selects it by that metadata. If a version
with this version number already exists, nothing is uploaded, so the job can be re-run.
``--dry-run`` prints what would be uploaded without a token.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path

API = "https://api.modrinth.com/v2"
PROJECT_ID = "LYkoD1S0"   # https://modrinth.com/project/hungerbridge
USER_AGENT = "HungerBridge-CI-release/1.0 (+https://github.com/HungerNet/HungerBridge)"


def request(method: str, url: str, token: str = None, body: bytes = None, content_type: str = None):
    headers = {"User-Agent": USER_AGENT}
    if token:
        headers["Authorization"] = token
    if content_type:
        headers["Content-Type"] = content_type
    req = urllib.request.Request(url, data=body, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=120) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise SystemExit(f"Modrinth {method} {url}: HTTP {error.code}: {error.read().decode(errors='replace')[:500]}")


def exists(version: str) -> bool:
    return any(v["version_number"] == version for v in request("GET", f"{API}/project/{PROJECT_ID}/version"))


def multipart(data: dict, jar: Path):
    boundary = uuid.uuid4().hex
    parts = [
        f'--{boundary}\r\nContent-Disposition: form-data; name="data"\r\nContent-Type: application/json\r\n\r\n'.encode()
        + json.dumps(data).encode() + b"\r\n",
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
        f"Content-Type: application/java-archive\r\n\r\n".encode() + jar.read_bytes() + b"\r\n",
        f"--{boundary}--\r\n".encode(),
    ]
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--version", required=True)
    parser.add_argument("--type", choices=["alpha", "beta", "release"], required=True)
    parser.add_argument("--artifacts", required=True, type=Path)
    parser.add_argument("--description", required=True)
    parser.add_argument("--dry-run", action="store_true")

    args = parser.parse_args()

    if "-dev." in args.version.lower():
        raise SystemExit("development builds must not be published to Modrinth")

    token = os.environ.get("MODRINTH_TOKEN")
    if not token and not args.dry_run:
        raise SystemExit("MODRINTH_TOKEN is not set (repository secret)")
    meta = json.loads((args.artifacts / "target.json").read_text())
    loaders, game_versions = meta["loaders"], meta["game_versions"]
    jars = [j for j in args.artifacts.glob("*.jar") if not j.name.endswith(("-sources.jar", "-dev.jar"))]
    if len(jars) != 1:
        raise SystemExit(f"{args.artifacts}: expected exactly one jar, found {[j.name for j in jars]}")
    data = {
        "project_id": PROJECT_ID,
        "name": f"HungerBridge {args.version}",
        "version_number": args.version,
        "changelog": args.description,
        "dependencies": [],
        "game_versions": game_versions,
        "version_type": args.type,
        "loaders": loaders,
        "featured": False,
        "status": "listed",
        "file_parts": ["file"],
        "primary_file": "file",
    }
    label = f"{jars[0].name} ({', '.join(loaders)}; Minecraft {', '.join(game_versions)})"
    if args.dry_run:
        print(f"would publish {label}: {json.dumps({k: v for k, v in data.items() if k != 'changelog'})}")
        return 0
    if exists(args.version):
        print(f"skip {label}: {args.version} is already on Modrinth")
        return 0
    body, content_type = multipart(data, jars[0])
    created = request("POST", f"{API}/version", token, body, content_type)
    print(f"published {label}: https://modrinth.com/project/hungerbridge/version/{created['id']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
