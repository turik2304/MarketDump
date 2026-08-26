# MarketDump — canonical agent guide

This is the canonical repository guide for Codex, Claude, and other coding agents. Product-specific entry files may point here, but must not redefine the safety or experiment policy.

MarketDump is a Kotlin/JVM crypto **paper-trading** bot, run as a rigorous experiment-control loop. Before doing anything, read the operating manual + current state.

## Source of truth — read first, in order
- **`docs/ops/loop/README.md` + `docs/ops/loop/context.md`** — system model, experiment protocol, KPI/guardrail catalog (STABLE).
- **`docs/ops/loop/current.md`** — volatile snapshot: what's running, the active experiment, the NEXT ACTION.
- **`docs/ops/loop/ledger.md`** — append-only experiment ledger; **AUTHORITATIVE for every keep / revert / rejected decision.**

## Archival — NOT current truth (do not treat as authoritative)
- **`docs/ultra/`** — point-in-time `/deepthink --ultra` research dumps. Frequently **superseded** by later rounds or the ledger. Before citing an ultra conclusion as current, **confirm it against the ledger**. See `docs/ultra/README.md`.
- **`docs/specs/`** — design records mapping to shipped commits (historical; describe what *was* built, not necessarily current intent).

When research and the ledger disagree, **the ledger wins.**

## Non-negotiable rails
- **Paper only — `bybitMode=DEMO` is the ONLY real gate** (`tradingMode` is metadata). Never enable a real-money path without explicit human approval.
- **Iterate direct-to-`main`; NEVER PR/preview deploys** — the preview env carries PRODUCTION Bybit keys = real money.
- **A push to `origin/main` is a production deployment.** Local commits do not deploy. Never push unless the operator explicitly authorizes that production deployment after its config and safety checks are verified.
- **Production SQL is read-only through `scripts/db-query.sh`.** Never point local application/backtest storage at production or bypass its read-only transaction.

Everything else lives in **`docs/ops/loop/context.md §9`**. Never loosen a live guardrail; change one experimental variable at a time; predict before measuring; offline-validate before publishing. A result-bearing registered gate is not a tuning session: obey its frozen runbook and branch exactly.

## Local build prerequisite

- The Gradle modules and production Docker image are pinned to **Java 21**. Gradle needs a discoverable JDK 21 toolchain even when its launcher runs on a different JDK.
- Do not change the toolchain merely to make an experiment run on an agent host. Any future Java migration is a separate, explicitly requested change that must update every module and both Docker stages and pass the full suite.
- Prefer `./gradlew --no-daemon ...` for one-shot evaluation runs when avoiding a lingering Gradle process matters.

## Git and attribution

- Keep history flat (cherry-pick/squash, not `merge --no-ff`) and preserve unrelated user changes and untracked files.
- Include `Powered-By: NuDev` plus a truthful, runtime-specific co-author trailer. Use `Co-Authored-By: OpenAI Codex <noreply@openai.com>` for Codex or `Co-Authored-By: Claude <noreply@anthropic.com>` for Claude.
- Do not put transient model names, plugin versions, context-window sizes, or another vendor's identity into commit attribution.
