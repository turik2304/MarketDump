# MarketDump Investigation Loop · v2

**North Star:** maximize risk-adjusted realized PnL. This folder is the **experiment control system** that drives it — not a notebook, a scientific loop where every change is an experiment with a predicted outcome, a pre-deploy check, and a measured keep/revert.

Lineage: PDCA/OODA + the agentic **observe → hypothesize → experiment → analyze → publish** cycle. Read `context.md` first — it's the full operating manual.

## Files
| File | Mutability | Purpose |
|------|-----------|---------|
| `context.md` | **stable** | Operating manual: OEC + guardrails, experiment protocol, system model, money funnel, KPI catalog, runbook, memory/RAG spec, env-knob enabler, evolutionary endgame, gaps, roadmap. **Entry point.** |
| `current.md` | **volatile** | This loop's snapshot — KPI values, health, funnel state, binding constraint. Overwrite each loop. |
| `ledger.md` | **append-only** | Every experiment: hypothesis → pre-check (OPE) → change (commit) → predicted → measured → keep/revert. Never edit past rows. |
| `gate-b2-runbook.md` | **stable** | Gate B2 terminal one-shot (Loop 38): sealed CLI, when-to-run, pre-committed branches. |
| `flat-park-deploy-checklist.md` | **stable** | Flat-park switch verification (cap=0 / Santiment-off / credentials) + standing park bands. |
| `gate-b-runbook.md`, `v2-dark-deploy-checklist.md` | historical | The Gate B1 era (dark-accrual cohort, 2026-07); superseded by the two rows above. |
| `sql/{kpis,health}.sql` | stable-ish | Reusable read-only extraction queries (OEC/KPIs incl. the OPE counterfactual; ops/guardrails/funnel). |

## The loop (one pass)
```
1 OBSERVE     run context.md §5 runbook + sql/* → write current.md
2 HYPOTHESIZE name the binding constraint on the OEC; pick ONE variable; predict the KPI delta (→ new ledger row, BEFORE acting)
3 PRE-CHECK   estimate value from logged data first (OPE on non_actions for gate changes; recompute expectancy for exit changes). ≤0 EV → abort.
4 SHADOW      (when available) run as challenger vs the live champion; compare on the OEC
5 PUBLISH     deploy ONE variable — prefer an ENV change over code (see context.md §7). Record commit + time.
6 MEASURE     after the window, run sql/kpis.sql windowed to [deploy,now]; compare to prediction
7 KEEP/REVERT beats OEC w/o breaching a guardrail → keep + improve this doc; else revert. Fill in the ledger row.
```

## Non-negotiables
- **One variable per loop. Predict before you measure.** Attribute by commit + time window + `cycleId`.
- **OEC, not vanity metrics.** Judge on net risk-adjusted PnL; guardrails (daily/weekly loss, drawdown, cost/PnL) must never regress — they're enforced in code.
- **Bootstrap ≠ profit.** Paper-bootstrap settings are permissive to *learn*; live settings are strict to *compound*. Never carry a `[PAPER-ONLY]` knob into a live profile. `bybitMode=DEMO` is the real paper gate; PR-preview deploys use PRODUCTION keys (real money) — direct-to-`main` only.

## Running it autonomously
See `context.md §12`. TL;DR: state lives in these files (compaction-safe — each iteration re-reads them). Start in a **fresh session** with `export CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=70` (compact at ~700K of the 1M window). Drive it **attended** with **self-paced `/loop`** (paste the prompt in §12); `/goal` for a milestone; cloud **Routines** only once it's battle-tested and risky actions are hard-gated (they run with no approval prompts). Hard rails: paper-only (`bybitMode=DEMO`), ask before any real-money/destructive/live-promotion action.

## For the agent running this
Read `context.md` → run the runbook → overwrite `current.md` → append one `ledger.md` row → propose/deploy ONE experiment → after the window, measure and record. When you change the system or learn something durable, fold it into `context.md`/`sql`. Don't loosen live safety to move a metric.
