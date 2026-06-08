# ATR auto-calibration — 3-way deep-research synthesis (Codex + Gemini + Claude)

**Date:** 2026-06-04 · **Mode:** `/deepthink --ultra` (Codex `--effort high`, Gemini `--effort high`, Claude w/ Explore recon)
**Question:** Should we auto-calibrate the ATR exit params? Via AI engines or math? Dynamic or static? Or keep AS IS?

## Verdict (unanimous, high confidence)
**Keep the live ATR exit geometry FROZEN. Do NOT auto-calibrate now. Do NOT use an LLM to pick exit numbers. Do NOT add per-regime/per-symbol/per-confidence conditioning yet.** Instead, build an **eval-only offline sweep/proposal harness** and let the live instrument run untouched to accumulate a clean outcome sample. A single, human-confirmed, global parameter change comes *later*, only after it clears a paired out-of-sample statistical gate.

The premise to challenge — "AI should tune ATR" — is rejected by all three. ATR exit tuning is a **numerical control problem with a tiny sample**, not a language problem.

## Current state (ground truth)
- `AtrExitPlanner` (strategy/.../AtrExitPlanner.kt:40-75, ATR math :95-112): SL% = clamp(ATR% × **1.25**, 0.8%, 8.0%); TP% = SL% × **1.6**; ATR = **simple mean** of 14 TRs on **1h**. Already volatility-adaptive (SL scales with ATR%); the 4 levers (mult, R:R, period, interval) are hand-set **global constants**.
- `ExitRuleBacktestRunner` reuses the SAME planner (not a copy) and already emits the right objective: **`avgRMultiple`** (risk-normalized), `profitFactor`, `expectancy`, win/MAE/unresolved. Enable gate = `avgR>0 ∧ PF≥1.2 ∧ ATR beats fixed` (:143-157).
- `SelfCalibrationWorker` = the safety template (shrinkage :289-290, per-cycle clamp :281-287, drift clamp :225-235, min-sample gate, audit-below-threshold) — but today calibrates model-trust + signal-confidence, **NOT exits**.
- Volatility **is measured** (`MarketStructure.volatilityPercent`/trend/range) and on every analysis context, but **not wired to exits**. A `HIGH_VOLATILITY` classifier is referenced (ADR-005 §7) but **undefined/placeholder**.
- **ADR-003 §11.2 Phase 2 already names this work:** "Self-teaching (ADR-001 §11) calibrates these [exit] parameters from DecisionOutcome data over time." → planned, deferred, no durable contract yet.
- **Sample:** 12 live closed outcomes (9 TP/3 SL), ~58 NoAction rows (25 OPE-scored). Self-teaching floor = 50. We are at 12.

## 1. Mechanism — Math, not AI (unanimous)
LLMs add no reliable edge to "1.25 vs 1.5 ATR stop"; they add nondeterminism, latency, cost, audit-friction, narrative overfit, and lookahead risk on the trading path. The planner is pure/deterministic and the backtest reuses it — that is the correct architecture. **LLM's only acceptable role is OUTSIDE the trading path:** summarize sweep reports, propose hypotheses for the deterministic grid, flag anomalies for human review. **Never per-decision LLM exit selection.**
- *Hybrid boundary (Gemini):* if AI is used at all, it votes a qualitative **regime** during entry consensus → a deterministic lookup table maps regime → a pre-backtested (mult, R:R). Numbers stay math-chosen.

## 2. Dynamic vs Static — Global static for now (unanimous)
SL is already dynamic via ATR%. Conditioning the *multiplier/R:R/period* on regime/symbol/confidence multiplies degrees of freedom the data can't support: 12 outcomes ÷ 3 regimes ≈ 4/bucket = catastrophic overfit.
- **Codex's sharper gate:** dynamic exits need **≥50 closed outcomes PER BUCKET**, not 50 total. Segment by symbol/regime for **diagnostics only** until then.
- **Codex's unique insight:** per-**confidence** exits are especially suspect — confidence is evidence about entry *direction*, not optimal *stop geometry*. Use confidence for entry gating/sizing, not exit distance, unless a paired eval later proves otherwise.

## 3. Do it now? — No. Freeze. (unanimous)
**Non-stationarity trap:** the exits ARE the measurement instrument. Any exit-geometry change re-routes which trades hit TP vs SL → prior & future outcomes become non-comparable → effectively resets the clean-sample counter. At n=12 the +619 USDT / 9-3 result has enormous uncertainty; tuning now manufactures false confidence.

**Concrete gate before any data-driven LIVE exit change (Codex, adopted):**
- ≥ **50 real closed outcomes** under the unchanged incumbent (matches the ADR self-teaching floor).
- ≥ **200 signal-conditioned backtest entries** (NOT grid-fallback), ≥50 per major symbol, ≥60 calendar days.
- Candidate beats incumbent on **paired out-of-sample** eval: 95% **block-bootstrap** (by day/cluster, not candle) lower bound of Δ mean net-R **> 0**, preferably ≥ **+0.05 R/trade**.
- Candidate also clears absolute floors `avgR>0 ∧ PF≥1.2` (mirrors the current enable gate).
- **Auto-apply** (vs human-confirmed) waits longer: ≥150 closed outcomes + repeated proposal agreement across windows.

## 4. If/when we calibrate — deterministic proposal pipeline (synthesis)
- **Objective:** maximize the paired-OOS lower-confidence-bound of mean net-R vs incumbent, using the backtest's existing net-PnL accounting + mark-to-window-end for unresolved. Report PF/expectancy/MAE/unresolved/both-touch — **don't optimize one fragile metric**. Regularize against trade-count drop-off (don't reward a giant SL that only triggers on one lucky outlier).
- **Small search space (Codex):** interval {5,60,240} · period {10,14,21,28} · stopMult {1.0,1.25,1.5,1.75,2.0} · R:R {1.2,1.4,1.6,1.8,2.0}; clamps unchanged initially.
- **Protocol:** rolling **walk-forward, time-ordered only** (no shuffled folds); bootstrap by **day/decision-cluster** (avoids autocorrelation overstating confidence).
- **Implementation path:**
  1. Extend `ExitRuleBacktestRunner` (:161) from "evaluate current AppConfig" → **sweep/proposal mode** over `config.copy(...)` candidates. (Eval-only; no live change.)
  2. Grid-fallback entries are **mechanics-only** (:38-41,:132-134) — they don't measure signal quality; proposal verdicts must use **signal-conditioned** entries.
  3. **Do NOT** reuse `NonActionScoringWorker` as a multi-config evaluator without refactor — it scores only current policy and skips primary-ATR-unavailable (:188-203).
  4. If/when an online ATR calibrator is added, **reuse `SelfCalibrationWorker`'s** shrinkage/clamps/drift/audit machinery; **propose-and-persist**, human flips.

## The one real divergence — Wilder's RMA timing
| | Gemini | Codex | Claude (adjudication) |
|---|---|---|---|
| ATR estimator | **Apply Wilder's RMA today** — zero data, fixes SMA's lag/window-exit cliff, standard ATR | RMA is the **#1 offline candidate to backtest first**, not a same-day live change | **Side with Codex on process, credit Gemini on substance.** RMA is genuinely better-behaved (no 14-candle discontinuity) and the lowest-DoF win — so it goes **FIRST in the sweep** — but it still changes live outcomes (non-stationarity), so it earns a live flip only by clearing the same avg-R OOS gate. Not free. |

Both also agree **Yang-Zhang / exotic estimators are not worth it** for 24/7 crypto perps (more complexity, another overfit path).

## The reframe that makes this actionable (Claude)
There are **two different N's**, and conflating them is the trap:
- **Live-outcome N = 12** → gates *flipping the live config* and *signal-conditioned proposal confidence*. Small. Wait.
- **Backtest synthetic-entry N** → already large on 21–90 days of klines → the **eval-only sweep harness is buildable and runnable NOW** with zero live risk.

So the honest "do something useful today without touching live": **build the sweep/proposal harness** (Phase 0, eval-only, like NonActionScoringWorker). It can immediately answer the *mechanics* questions (RMA-vs-SMA estimator behavior; is any lever wildly mis-set) on grid entries. Its *signal-conditioned* verdicts stay untrustworthy — and the live flip stays blocked — until the 50-outcome / 200-signal-entry / 60-day gate is crossed. **Build the measurement now; change the instrument later.**

## Recommended path (loop-shaped)
- **Now:** keep exits AS-IS frozen; keep accruing toward 50 live outcomes (currently 12). No live change.
- **Loop 19 (eval-only, optional, safe):** spec the `ExitRuleBacktestRunner` sweep/proposal mode (`config.copy()` candidates → avgR/PF/expectancy table + RMA-vs-SMA as candidate #1; walk-forward; day-bootstrap CI). Writes proposal reports + telemetry; **changes nothing live.** Mirrors the eval-only discipline of B.P0′.
- **Later (gated, human-confirmed):** when the gate is met and a candidate (likely RMA and/or a R:R/mult tweak) clears paired-OOS Δnet-R>0 with CI, do **one** global `config` flip through full spec→review→confirm. Add the durable contract (ADR-006 or ADR-003 Phase 2 follow-up) before any *online* auto-calibrator.
- **Regime/dynamic exits:** deferred until ≥50 outcomes **per bucket**; first define the `HIGH_VOLATILITY` classifier (currently a placeholder) and feed `MarketStructure.volatilityPercent` as diagnostics only.
