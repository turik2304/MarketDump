# Loop 19 — ATR Exit Sweep / Proposal Harness (EVAL-ONLY)

**Status:** FINAL — Codex plan-review folded (P0 `gridEntries` cell-safety, P1 `perTrade` bucketing, P2 `MS_PER_DAY`); SHIP. Ready for /dev.
**Source of truth:** [ADR-006](../../adr/006-adaptive-exit-tuning.md) §4.4 (gate) / §4.6 (harness) / §4.7 (Wilder-RMA)
**Loop:** 19 · **Date:** 2026-06-04 · **bybitMode:** DEMO (paper)

## Goal
A deterministic, **eval-only** offline harness that scores a 600-candidate grid of exit configs against the incumbent over historical PUBLIC Bybit klines, reusing the existing `ExitRuleBacktestRunner` simulator verbatim, and prints a ranked **proposal report**. **Changes no live behavior.**

## Non-goals / guardrails (hard)
- **Eval-only:** NO `AppConfig`/live change, NO orders, NO DB writes, NO auto-apply, **NO live env knob for the estimator** (constructor-param only). Output = printed/file report.
- **NEVER prod DB.** `exitSweep` uses PUBLIC klines only and does **not** init `storageModule` (unlike `:app:exitBacktest`) → entries are GRID-fallback (mechanics-only). Signal-conditioned eval is a later step via a *local* fixture, never prod.
- **Lookahead-free by reuse:** reuse `fetchRange` (safe-end cap), `atrPlanFor`/`simulate`/`netPnlPercent` unchanged. RMA warmup is strictly BEFORE the entry window.
- **Production byte-unchanged:** Wilder-RMA is a non-default `AtrEstimator.SMA` default on `AtrExitPlanner`; the live planner + all existing tests produce identical numbers.

## Correctness insight — entry invariance
Entry sets depend on **ATR interval + period** only. So **{stopMult, rr, estimator} preserve the entry set** (paired comparison valid); **{interval, period} change it** (unpaired). ⇒ the paired block-bootstrap Δ-CI is computed **only within the incumbent's (interval, period) cell**; across cells, report unpaired avg-R ranking + floors and mark CI **N/A (different entries)**.

## Design (reconciled)

### A. `AtrEstimator` — constructor param, eval-only (NO AppConfig)
- **strategy/AtrExitPlanner.kt:** add `enum class AtrEstimator { SMA, WILDER_RMA }`. Constructor → `AtrExitPlanner(config, estimator: AtrEstimator = AtrEstimator.SMA)`. `atrOf(candles, period, estimator: AtrEstimator = AtrEstimator.SMA)`; `resolveAtr` passes the constructor estimator. SMA branch = current `takeLast(period).average()` verbatim (default → byte-unchanged). WILDER_RMA: seed = SMA of first `period` TRs, then `atr = (prev*(period-1) + tr)/period` over the remaining TR history. `period+1` min; non-positive → null (unchanged contract). **No AppConfig field, no env knob.**

### B. `ExitRuleBacktestRunner` — minimal additive surface (existing `run()`/`BacktestReport` untouched)
- Add `atrPlanFor` **overload**: `atrPlanFor(direction, entryPrice, preEntry, candidateConfig: AppConfig, planner: AtrExitPlanner): ExitPlan?` (uses `candidateConfig.exitAtrInterval` as the snapshot map key + the passed estimator-aware `planner`). The existing 3-arg `atrPlanFor` delegates with `config` + the private planner → existing tests unchanged.
- Extract per-trade math from `aggregate()` into a reusable `internal fun perTrade(direction, entryPrice, plan, touch, tieBreak): RealizedTrade` where `RealizedTrade(netPnlPct, rMultiple: Double?, maePct, unresolved: Boolean)` (rMultiple null when riskPct ≤ 0). **`aggregate()` MUST keep exact current semantics** (P1): bucket win/loss by realized `netPnlPct > 0.0` (NOT by touch outcome), `unresolved` stays a diagnostic counter only, MAE from `touch.maePct`. The sweep reuses `perTrade`. `ArmStats` unchanged. (No `TradeEval`/`BacktestReport` changes → `:app:exitBacktest` byte-identical; assert with the existing unresolved mark-to-window-end fixture.)
- `fetchRange`, `gridEntries`, `simulate`, `netPnlPercent` stay `internal` and are called by the sweep (same package).

### C. `ExitSweepRunner` (new, app/backtest) — the driver
- Grid (ADR-006 §4.6): `interval{5,60,240} × period{10,14,21,28} × stopMult{1.0,1.25,1.5,1.75,2.0} × rr{1.2,1.4,1.6,1.8,2.0} × estimator{SMA,WILDER_RMA}` = **600** candidates. Candidate = `base.copy(exitAtrInterval, exitAtrPeriod, exitAtrStopMultiplier, exitRewardRiskRatio)` + estimator.
- **Fetch once** (no per-candidate refetch, no caching wrapper needed): per symbol, per distinct ATR interval fetch `atrCandles` over `[startMs − warmup, nowMs]` (**warmup = maxPeriod×5 candles** of that interval, so RMA is well-seeded and the earliest entry has history); fetch `pathCandles` over `[startMs, nowMs]`. Reuse `fetchRange`.
- **Entries per (interval, period) cell, generated once:** add `gridEntries(atrCandles, cellConfig: AppConfig)` + `entryStride(cellConfig)` overloads — the existing no-arg versions close over the runner's `config` (interval/period/stride), so a base runner would mis-generate every non-incumbent cell (P0). Generate with the **cell's** config, filtered to `entryTimeMs ≥ startMs` (warmup excluded — lookahead-safe). Shared across that cell's {mult × rr × estimator}.
- **Per candidate:** for each entry → `entryPrice = path[firstIdx≥entryTimeMs].open`; `preEntry = atrCandles[0..atrIndex]`; `plan = atrPlanFor(dir, entryPrice, preEntry, candidateConfig, AtrExitPlanner(candidateConfig, estimator))`; `null ⇒ uncovered (record, skip)`; `touch = simulate(...)`; `(netPnl, R) = perTrade(..., SL_FIRST)`; record `PlannedEval(entryId = symbol|entryTimeMs|dir, entryTimeMs, netPnl, R)`. Aggregate → `CandidateStats(avgR, PF, expectancy, MAE, coveredN, entryN)`.
- **Incumbent** = candidate matching the loaded config's cell (interval/period/mult/rr, SMA).
- **Rank** by SL-first `avgRMultiple`; flag `clearsFloor` (avgR>`MIN_AVG_R` ∧ PF≥`MIN_PROFIT_FACTOR`, reuse the companion consts) and `beatsIncumbent`.
- **Paired OOS block-bootstrap** (only candidates in incumbent's interval+period cell): align with incumbent by `entryId` on **common entries where BOTH have a valid plan**; require `coveredCommon ≥ 0.95 × incumbentN` else flag `low-coverage` (cannot win by skipping hard trades). Δ = candR − incR per common entry; group by **UTC day** (`entryTimeMs / MS_PER_DAY`; define a local `private const val MS_PER_DAY = 86_400_000L` in ExitSweepRunner — the runner's is private, P2); resample whole days, `kotlin.random.Random(FIXED_SEED)`, B=1000; CI lower bound = 2.5% quantile of bootstrapped mean Δ. Deterministic (fixed seed, sorted day keys, fixed B).
- **Walk-forward** (time-ordered expanding folds; train→next unseen test) → per-candidate OOS avg-R (mean over test folds; folds with <N trades → `n/a`). No shuffled folds.

### D. Gate semantics (honesty)
- Per candidate `GATE` column: **geometry-PASS** = clearsFloor ∧ beatsIncumbent ∧ pairedCI-lower>0 ∧ coverage-ok.
- **`fullGate = geometry-PASS ∧ signalConditioned`.** `exitSweep` is grid-only ⇒ `signalConditioned=false` ⇒ **`fullGate` is always false**; the report states "mechanics-only — NOT ADR-006 §4.4-eligible; re-run signal-conditioned (local fixture) before any proposal." Never claims eligibility from grid entries.

### E. Report (`SweepReport.render()`)
- Header: window, warmup, symbols, **MECHANICS-ONLY (grid)** banner, incumbent cell + stats, candidate count (600), bootstrap seed + B.
- Incumbent baseline + the **RMA-vs-SMA** comparison for the incumbent geometry (the §4.7 headline read).
- Top-K by avg-R: interval/period/mult/rr/estimator, N, coverage, avg-R, PF, expectancy, MAE, OOS avg-R, paired-CI (or `N/A diff-cell` / `low-coverage`), GATE (geometry-PASS/FAIL), and `fullGate=false`.
- Caveats printed: (1) 600 candidates ⇒ multiple-comparison false-positive risk — proposal-only, not an apply signal; (2) at current N the paired-CI almost certainly won't pass — value now = mechanics + RMA-vs-SMA; **no live flip implied** (ADR-006 §4.1).
- Write `build/exit-sweep/260604-report.md` + stdout. No DB, no AppConfig write.

### F. CLI + Gradle
- New `app/.../backtest/ExitRuleSweepMain.kt` with `main(args)` (symbols override; default BTCUSDT, ETHUSDT). Wraps `bybitPublicKlineProvider(httpClient, config.bybitMode)`; **no Koin/storage**. Mirrors exitBacktest's HttpClient lifecycle.
- `app/build.gradle.kts`: `tasks.register<JavaExec>("exitSweep")` group=verification, `mainClass = "com.marketdump.app.backtest.ExitRuleSweepMainKt"`, `classpath = sourceSets["main"].runtimeClasspath`.

## Files
| File | Change |
|------|--------|
| `strategy/.../AtrExitPlanner.kt` | + `AtrEstimator` enum; constructor `estimator=SMA`; `atrOf(…, estimator=SMA)` + WILDER_RMA branch; `resolveAtr` passes it |
| `app/.../backtest/ExitRuleBacktestRunner.kt` | + `atrPlanFor` candidate overload; + `gridEntries(atrCandles, cellConfig)` & `entryStride(cellConfig)` overloads (P0); extract `perTrade(...)→RealizedTrade` (aggregate delegates, semantics preserved, P1) — all additive |
| `app/.../backtest/ExitSweepRunner.kt` | **new** — grid, single-fetch+warmup, per-cell entries, candidate eval, paired day-block bootstrap, walk-forward, `SweepReport.render()` |
| `app/.../backtest/ExitRuleSweepMain.kt` | **new** — `main()` (public klines, no DB) |
| `app/build.gradle.kts` | **new** `exitSweep` JavaExec task |
| tests | `AtrExitPlannerTest` (+RMA fixture; SMA default unchanged), `ExitRuleBacktestRunnerTest` (atrPlanFor overload; `gridEntries` cell-safety: interval5/period10 ≠ interval60/period14 entry indices; `perTrade`/aggregate byte-compat incl. the unresolved mark-to-window-end fixture), `ExitSweepRunnerTest` (grid=600, kline-reuse, deterministic bootstrap, coverage gating, grid-only⇒fullGate=false, RMA≠SMA) |

## Implementation order
1. `AtrEstimator` + defaulted `atrOf`/constructor + RMA tests (SMA proven unchanged).
2. `atrPlanFor` overload + `gridEntries(cellConfig)`/`entryStride(cellConfig)` overloads (P0) + `perTrade→RealizedTrade` extraction with semantics preserved (P1; assert existing aggregates byte-unchanged).
3. `ExitSweepRunner`: fetch+warmup, per-cell entries, candidate eval, aggregation.
4. Paired day-block bootstrap + walk-forward + `render()`.
5. `ExitRuleSweepMain` + Gradle task.
6. Tests; run `:app:exitSweep`.

## Risks / edge cases
- **Lookahead:** none added — warmup is pre-window; entries `≥ startMs`; ATR over `[0..atrIndex]`; path strictly after. Estimator only changes the ATR *value* over already-closed candles.
- **Runtime:** 600 candidates × symbols; all in-memory after ~(symbols × {3 intervals + path}) fetches. If slow, `--quick` = incumbent cell × {mult×rr×estimator} via args.
- **Coverage gaming:** paired Δ on common-valid entries + ≥95% coverage flag.
- **Bootstrap validity:** paired only within same (interval,period); by-day resample (intra-day autocorrelation); fixed seed ⇒ deterministic/testable.
- **Multiple comparisons:** 600 candidates ⇒ false positives; report stays proposal-only; CI-lower gate mitigates, note in report.
- **`:app:exitBacktest` regression:** all changes additive/defaulted ⇒ byte-identical (assert).

## Verification
`./gradlew :core:test :strategy:test :app:test` green (SMA-unchanged, aggregate-unchanged, RMA values, bootstrap determinism, coverage gating, grid-only⇒fullGate=false). Then `./gradlew :app:exitSweep --args="BTCUSDT ETHUSDT"` → proposal report; CHECK interprets (RMA-vs-SMA signal; no gate pass at current N; mechanics-only).
