# Experiment Ledger (APPEND-ONLY)

Row = hypothesis → **pre-check (OPE/backtest)** → change (commit/env) → predicted KPI effect → measured delta after the wait → keep/revert.
**Attribution:** window KPI queries to `[deploy_time, now]` and/or `cycleId`/`source_cycle_id`. Record commit SHA + deploy time.
Status: ✅ deployed/kept · 🔬 measuring · ⏳ proposed · ↩ reverted

---

## Deployed (foundation — bot wasn't ingesting/observable before these)

| Date | Hypothesis / goal | Change (commit) | Pre-check | Predicted | Measured | Status |
|------|-------------------|-----------------|-----------|-----------|----------|--------|
| 2026-05-29 | Bybit ticker `lastPrice`-required bug drops delta frames → no market data → AI abstains | strict v5 DTO + snapshot/delta split (`069675b`) | — | price/funding/OI persist; WARN flood→0 | ✅ 0 parse WARNs; market_events repopulated; AI cites real prices | ✅ keep |
| 2026-05-29 | non_actions never persisted (entryPrice dropped on reject gates) → no counterfactual data for OPE | hoist entryPrice + pass to gates (`3c090b4`) | — | non_actions rows on conf/consensus rejects | pending repopulation | 🔬 |
| 2026-05-29 | `analysis_results.primary_symbol` null on empty-signal rows | stamp analyzed symbol (`3c090b4`) | — | primary_symbol non-null all rows | pending | 🔬 |
| 2026-05-29 | free-form `signalType` fragments signal_calibrations | enumerated vocab in prompt (`3c090b4`) | — | canonical signalType labels | pending | 🔬 |
| 2026-05-29 | cold-start cycle runs on ~seconds of data → low confidence | `analysisStartupWarmupMinutes=2` (`3c090b4`) | — | richer first-cycle context | pending | 🔬 |
| 2026-05-29 | empty Bybit `side=""` could crash position sync | defensive guard (`3c090b4`) | — | no crash on flat/drift positions | n/a until a position exists | ✅ keep |

---

## Proposed roadmap (pick ONE per loop; predict → pre-check → deploy → measure)

### Phase A — enable fast loops
| Pri | Hypothesis | Change | Pre-check | Predicted | Status |
|-----|-----------|--------|-----------|-----------|--------|
| **A.P0** | Loop is slow: trading thresholds are hardcoded, not env-mapped | env-mapped `minAverageConfidence`, `minConsensusRatio`, `analysisCycleIntervalMinutes`, `minOutcomesForSelfTeaching`, `maxDailyLossPercent`, `maxWeeklyLossPercent`, `cooldownMinutes`, `maxRiskPerTradePercent`, `maxPositionSizePercent`, `reversalConfidenceThreshold` in `AppConfigLoader` (`1175f60`) | n/a | every later experiment = env change (minutes) not a code deploy | ✅ **Loop 1 done** (`1175f60`) — defaults unchanged, tests added |

### Phase B — bootstrap the flywheel (PAPER)
| Pri | Hypothesis | Change | Pre-check (mandatory) | Predicted | Risk |
|-----|-----------|--------|-----------------------|-----------|------|
| **B.P0** | We can know if lowering the gate is +EV before doing it | verify/wire `non_actions.hypothetical_outcome_percent` backfill; run OPE (`sql/kpis.sql §6`) | — | counterfactual expectancy of rejected ~0.59 trades known | none |
| **B.P1** | 0.6 gate blocks ~0.59 consensus → 0 trades `[PAPER-ONLY]` | `minAverageConfidence` 0.6→0.55 | **B.P0 must show +EV** | pass rate 0→>0; first decisions+outcomes | paper sim losses |
| **B.P2** | 240m + 2 symbols too slow to reach calibration floor | cadence→60m `[PAPER-ONLY]`; universe→top-N perps; `minOutcomes` 50→20 | — | trades/day ↑ ~Nx; calibration starts in days | watch AI spend vs cap |

### Phase C — make trades profitable (CRITICAL before any live)
| Pri | Hypothesis | Change | Pre-check | Predicted | Risk |
|-----|-----------|--------|-----------|-----------|------|
| **C.P0** | Exit math is structurally unprofitable: +3% TP vs ~20% SL ⇒ ~1:6.7 reward:risk, needs ~87% win rate | replace fixed TP/SL with ATR/volatility-adaptive TP+SL + partial-TP + trailing (the "Phase 2" deferral in `BybitTradeExecutorImpl.kt:35`) | recompute expectancy over closed outcomes with new rule | profit factor > 1.3; positive expectancy | medium — backtest first |
| **C.P1** | AI has no memory of past trades (RAG stubbed) | implement `KnowledgeRetriever` + embed `decision_outcomes` + populate `AnalysisContext.retrievedExperiences` + pgvector column | offline: do retrieved-context prompts score better on held-out cycles? | higher signal quality / win rate | low (paper) |
| **C.P2** | Can't measure risk-adjusted return | add `portfolio_snapshots` (gap #1); populate fees/slippage (gaps #2,#3) | — | Sharpe/drawdown/cost KPIs computable | low |

### Phase D — automate & scale
| Pri | Hypothesis | Change | Predicted |
|-----|-----------|--------|-----------|
| **D.P0** | Manual one-shot tuning is slow & biased | shadow/challenger harness + multi-armed bandit over threshold/cadence/model-weights | online auto-selection, auto-rollback |
| **D.P1** | Hand-tuning the genome won't find the optimum | AlphaEvolve-style propose→evaluate(paper PnL)→select loop over the config genome | continuous self-improvement |
| **D.P2** | Live readiness | strict live profile; promote only behind `LIVE_UNDERPERFORMS_PAPER` guard + 30–60d paper + cost/slippage modeled | safe live compounding |

**Recommended next:** ~~A.P0 (env knobs)~~ ✅ done (`1175f60`) → **B.P0 next** (verify `non_actions` backfill after `3c090b4` repopulates, run the OPE counterfactual) → branch on result. Note C.P0 (exit math) is the highest *profit* lever and gates any live trading regardless of bootstrap progress.

---
<!-- Append new loop rows below. Never edit rows above. -->
