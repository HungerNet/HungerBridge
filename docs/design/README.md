# HungerBridge design documents

These are design proposals for work that builds on the 2026-11 release-readiness pass. Each document opens with a plain-language summary
covering the problem, the proposal, the effort, and the decisions an owner needs to make.
After that comes an implementation spec precise enough to build from directly: files,
formats, tests, acceptance criteria and an ordered task list.

| Doc | Scope | Repos | Effort | Status |
|---|---|---|---|---|
| [01 — Engineering foundations](01-engineering-foundations.md) | Boot tests in CI, reproducible versions + Renovate, OpenAPI contract, target-variable rename | HungerBridge, HungerBridgePy | M | §1 boot tests, §3 OpenAPI contract and §4 `HB_TARGET`: **done**; rest proposed |
| [02 — Features](02-features.md) | Structured event stream, player management, Prometheus metrics, async client, CLI, safe restart | both | L (split into 6 shippable parts) | §1 event stream and §2 player management: **done** (`ENDPOINTS.md` describes them as built); rest proposed |
| [03 — Security hardening](03-security-hardening.md) | Signed query strings, TLS / reverse proxy, per-token IP binding + rate limits, `show_console` | both | M | §1 (as signature version 2), §2.1, §2.2, §3 (per policy, not per token) and §4: **done**; §2.3 built-in HTTPS proposed |
| [04 — Bigger bets](04-bigger-bets.md) | Velocity proxy plugin, NeoForge (done in 5-alpha.5), web dashboard | HungerBridge (+ new repo for dashboard) | XL, spike first | Exploratory |

Effort scale: **S** ≈ under a day, **M** ≈ 1–3 days, **L** ≈ 1–2 weeks, **XL** ≈ multi-week.

## Recommended order

1. **01 §2 pinned versions**, so a CI failure means the code changed and not that the
   dev bundle moved.
2. **02 §3 Prometheus metrics**, which can reuse what `/server/status` reads.
3. Everything else, depending on demand.

## Conventions used in every doc

- **Protocol compatibility.** New server features must not break HungerBridgePy 2 (protocol v2). New behaviour is opt-in, either through a new endpoint or a field old
  clients ignore. Breaking changes require a new protocol version (see 03 §1).
- **Thread rules.** All game-state access goes through `PlatformScheduler` (Paper/Folia) or
  `VanillaCommandExecutor.onServerThread` (Fabric, NeoForge), with timeouts.
- **Permissions.** Every new endpoint gets its own node, registered in
  `common/.../security/Permissions.KNOWN` and documented in `ENDPOINTS.md`.
- **Tests.** Each feature ships:
  - Java unit or in-process tests in `BridgeServerIntegrationTest` style;
  - HungerBridgePy unit tests against the fake server;
  - new cases in `tests/test_live.py`, which run against all 12 real servers through 01 §1.
