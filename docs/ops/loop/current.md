# Current Snapshot (VOLATILE — overwrite each loop)

**Loop:** 0 (baseline)  ·  **As of:** 2026-05-29 ~11:00 UTC  ·  **Deployed:** `3c090b4`  ·  **bybitMode:** DEMO (paper)

## Service state
- App: **stopped by operator** to clear tables; `3c090b4` push redeploys/restarts. DB: up.
- Tables: **truncated to 0** (clean slate; pre-clear snapshot `pre-clear-20260529-105805.sql`).
- Pre-clear session: 0 WARN / 0 ERROR; Bybit ingestion + AI calls healthy.

## OEC & guardrails
- **OEC = net risk-adjusted realized PnL.** Current value: **n/a (0 trades)**.
- Guardrails (wired, enforced): daily-loss 3% / weekly 7% / leverage 3x / pos 5% / risk-per-trade 1% / exposure 30% / cooldown 60m. None breached (no trades).

## Funnel — binding constraints
| Stage | Value | Note |
|-------|-------|------|
| consensus pass rate | **0%** | conf ~0.59 vs 0.6 gate → **Constraint #1** |
| trades opened | **0 all-time** | flywheel never started |
| expectancy / PnL | n/a | no outcomes |
| **exit reward:risk** | **~1:6.7 (latent)** | +3% TP vs ~20% SL → needs ~87% win rate → **Constraint #2, gates live** |
| AI cost | ~$0.6–1.2/cycle vs $30/day | spend, no return |
| Sharpe/drawdown | not computable | no equity series (gap #1) |

## Verify after `3c090b4` repopulates (last loop's experiments → measuring)
1. `non_actions` gets rows on confidence-rejected cycles? (enables OPE pre-checks) — **prereq for B.P0/B.P1**
2. `analysis_results.primary_symbol` non-null on empty-signal rows?
3. `signalType` converging on the enumerated vocabulary?
4. First post-restart cycle confidence vs cold-start ~0.59 (warm-up effect)?
5. `jsonb_typeof(decision_outcomes.payload)` once a trade exists.

## Binding constraint this loop
Pass rate = 0 → nothing trades → no outcomes → no calibration, and **even if it traded, exits are ~1:6.7 reward:risk**. So: bootstrap trading (Phase B) AND fix exits (Phase C.P0) are both required for money; A.P0 (env knobs) unblocks fast iteration on both.

## Next action
~~A.P0 env-map the trading knobs~~ ✅ **done — Loop 1 (`1175f60`)**: gate/consensus/cadence/risk/calibration knobs are now `MARKETDUMP_*` env-tunable (defaults unchanged), so bootstrap experiments are Coolify env changes, no redeploy-of-code.
**Loop 2 → B.P0:** after `3c090b4`+`1175f60` redeploy repopulates data, confirm `non_actions.hypothetical_outcome_percent` is backfilled and run the OPE counterfactual (`sql/kpis.sql §6`) — only if rejected-trade EV > 0 do B.P1 (lower the gate via env). See `ledger.md`.
