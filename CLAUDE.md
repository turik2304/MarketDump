# MarketDump — agent guide

MarketDump is a Kotlin/JVM crypto **paper-trading** bot, run as a rigorous experiment-control loop. Before doing anything, read the operating manual + current state.

## Source of truth — read first, in order
- **`docs/ops/loop/README.md` + `context.md`** — system model, experiment protocol, KPI/guardrail catalog (STABLE).
- **`docs/ops/loop/current.md`** — volatile snapshot: what's running, the active experiment, the NEXT ACTION.
- **`docs/ops/loop/ledger.md`** — append-only experiment ledger; **AUTHORITATIVE for every keep / revert / rejected decision.**

## Archival — NOT current truth (do not treat as authoritative)
- **`docs/ultra/`** — point-in-time `/deepthink --ultra` research dumps. Frequently **superseded** by later rounds or the ledger. Before citing an ultra conclusion as current, **confirm it against the ledger**. See `docs/ultra/README.md`.
- **`docs/specs/`** — design records mapping to shipped commits (historical; describe what *was* built, not necessarily current intent).

When research and the ledger disagree, **the ledger wins.**

## Non-negotiable rails
- **Paper only — `bybitMode=DEMO` is the ONLY real gate** (`tradingMode` is metadata). Never enable a real-money path without explicit human approval.
- **Iterate direct-to-`main`; NEVER PR/preview deploys** — the preview env carries PRODUCTION Bybit keys = real money.

Everything else lives in **`context.md §9`** (operating invariants: never loosen a live guardrail, one variable per loop, predict-before-measure, offline-validate, `scripts/db-query.sh` read-only) — read it before changing behavior. Commits: flat history (cherry-pick/squash, not `merge --no-ff`) + trailers `Powered-By: NuDev 1.0.56` and `Co-Authored-By: Claude Opus 4.8 (1M context) <noreply@anthropic.com>`.
