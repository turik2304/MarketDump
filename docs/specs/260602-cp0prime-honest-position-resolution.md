# C.P0′ — Honest Position-Resolution (backtest gate fix + orphan reconciliation)

## Context
C.P0 (adaptive ATR exits) shipped DARK (`b55ced6`, deployed healthy 2026-06-02). But two bugs share ONE root cause — **never-resolving positions are scored as "free"** — and together they (a) make the mandatory enable-gate unsatisfiable and (b) wedge production:

- **Backtest gate (symptom A):** `ExitRuleBacktestRunner.aggregate()` excludes `Outcome.UNRESOLVED` trades from PF/avgR/expectancy (only counts them). Fixed's 20% stop is rarely first-touch → `grossLoss≈0` → `fixed.profitFactor = +∞`. The gate `isEnableEligible` requires `atr.profitFactor > fixed.profitFactor` → `> +∞` → **can never pass**, regardless of ATR quality. Confirmed by today's grid run (fixed 100% win / ∞ PF / 52% unresolved). This holds on signal-conditioned entries too.
- **Production wedge (symptom B):** `OutcomeReconciliationWorker` matches a still-running position only if `pos.openedAt <= decision.timestamp` (`OutcomeReconciliationWorker.kt:137`). But `openedAt = pos.createdTime` (exchange fill time, a few seconds *after* the decision — `BybitTradeExecutorImpl.kt:105`), so a freshly-opened position FAILS the live-match → falls through to closed-PnL (empty, it's still open) → after `outcomeOrphanHours=6.0` writes a FAKE outcome (`exit_reason=UNKNOWN`, `pnl=0`, `exitPrice=entryPrice`) and marks the decision closed (`writeOrphan`, `:227-268`) — even though the position is still open on the exchange. Result: fake break-even outcomes poison calibration; the open position keeps blocking new same-direction trades (`same_direction` NoAction); 0 real outcomes since 06-01.

Goal: make the enable-gate **trustworthy** (so a genuinely good ATR config CAN pass) and make outcome capture **honest** (no fabricated outcomes; never orphan-close a still-open position). This does NOT enable ATR — `exitAtrEnabled` stays false.

## Part 1 — Backtest gate (pure; ZERO runtime/trading impact)
**File:** `app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt` (+ test)

1. **Mark unresolved trades to window-end.** `simulate()` (`:369-393`) currently returns `Touch.Unresolved(maePct)` and discards the final price. Extend `Touch.Unresolved` to carry the window-end mark price (`path.last().close`; entryPrice if path empty). In `aggregate()` (`:410-459`), the `Outcome.UNRESOLVED` branch computes a real PnL `netPnlPercent(direction, entryPrice, markPrice)` and an R-multiple `pnl/riskPct`, bucketed by sign — **`pnl > 0` → win; `pnl <= 0` → loss** (exact-zero marks are losses, never free; matters under zero-fee test configs) — so **every** trade contributes to PF, avgR, expectancy, win-rate, avgWin/avgLoss. Keep `unresolved`/`unresolvedRatePct` as **diagnostics only** (count of trades that never hit TP/SL, now marked). Lookahead-free invariant is preserved (mark uses the last candle already in the path window).
2. **Rework `isEnableEligible` (`:150-152`) so it is satisfiable.** Keep the absolute ATR floor (`atr.avgRMultiple > 0 && atr.profitFactor >= 1.2`). For "beats fixed," require **`atr.avgRMultiple > fixed.avgRMultiple`** (risk-normalized, robust). **DROP** the hard `atr.profitFactor > fixed.profitFactor` clause (the +∞ trap) — keep PF-vs-fixed in the printed report for transparency only (report-only, not a gate). After marking, fixed's ∞ collapses to a real number anyway; dropping the hard clause guarantees the trap can never recur.
3. **Tests** (`ExitRuleBacktestRunnerTest.kt`): update the unresolved test (`:150-162` — `unresolved` still counts, but `wins+losses` now includes them); update verdict tests (`:202-210` — new `isEnableEligible` logic). Add: a mark-to-window-end test (an unresolved short drifting up → marked as a loss with `pnl=(entry−final)/entry`); a regression proving a fixed arm with `∞` PF no longer blocks an ATR arm that clears the floor and beats fixed avg-R.

## Part 2 — Production orphan-reconciliation (runtime behavior change; DEMO-safe)
**File:** `app/src/main/kotlin/com/marketdump/app/OutcomeReconciliationWorker.kt` (+ test)

1. **Reorder `reconcileDecision` to closed-PnL-FIRST** (Codex): (i) crash-recovery (existing outcome → markClosed) — unchanged; (ii) `fetchClosedTrades` → if a real close matches, `writeOutcome` (source of truth; avoids a newer same-side live position shielding an older closed decision); (iii) only if no close, check live positions; (iv) only if no close AND no live position → orphan policy.
2. **Fix the live-position match predicate** (`:137`): replace `pos.openedAt <= decision.timestamp` with `openedAt == null || openedAt >= decision.timestamp - outcomePositionMatchGraceMinutes` (a position fills slightly *after* its decision). Closed-PnL-first ordering removes the original "later re-open shields older decision" concern that motivated the (inverted) guard.
3. **Replace `writeOrphan` fake-outcome behavior** (`:227-268`): **never fabricate a `DecisionOutcome`.**
   - **Live orphan** (a live position still exists past `outcomeOrphanHours`): do NOT write an outcome, do NOT markClosed — emit telemetry `ORPHAN_STILL_OPEN`, **throttled per `decisionId`** (first crossing + coarse periodic repeats, NOT every 2-min cycle — Codex P2). It keeps reconciling until it actually closes (then closed-PnL-first records the real outcome).
   - **True orphan** (no live position AND no closed-PnL record past the window): `markClosed` WITHOUT writing a `DecisionOutcome`; emit `ORPHAN_MARKED_CLOSED_NO_OUTCOME`. (This auto-excludes orphans from calibration — `SelfCalibrationWorker` only reads outcome rows — so no separate calibration filter is needed.)
4. **Defer on zero/unavailable equity** (Codex): in `writeOutcome`, if `portfolioEquity <= 0` (balance fetch failed), skip this cycle and retry next, rather than persisting `portfolioEquityAtClose=0` (the observed 0.0).
5. **Guard the destructive branch against transient API failures (Codex P1 — important).** `getOpenPositions()`/`fetchClosedTrades()` currently swallow exceptions and return `emptyList()` (`BybitTradeExecutorImpl.kt:108-111,155-158`), so a transient Bybit/API failure would be misread as "no live position / no close" and could trigger the destructive **true-orphan `markClosed`**. Surface read success vs failure (e.g. the per-cycle position fetch throws or returns a result type that distinguishes empty-but-confirmed from unavailable), and run the orphan policy **only after confirmed-successful position AND closed-PnL reads** — otherwise skip the cycle. The still-running and live-orphan paths are non-destructive; only the true-orphan `markClosed` needs this guard. (Same "ambiguous state treated as definitive" failure class as the original bug.)
6. **Out of scope (deferred):** auto-flatten of stale positions — an outward trading action. If ever added it must be DEMO-gated, default-off, config-validated against LIVE. Not in this loop; the 2 stale demo shorts are cleared operationally (below).

**Config:** `core/.../config/AppConfig.kt` — env-expose existing `outcomeOrphanHours` (`:82`); add `outcomePositionMatchGraceMinutes: Long = 10`. `app/.../AppConfigLoader.kt` — parse `MARKETDUMP_OUTCOME_ORPHAN_HOURS` + `MARKETDUMP_OUTCOME_POSITION_MATCH_GRACE_MINUTES` via the existing `parsed(...)?.let{parseX}?:base.x` pattern (~`:212`), into `base.copy(...)`, and log in the resolved-config line. **Validate bounds (Codex P2):** `require(outcomeOrphanHours > 0)` and `require(outcomePositionMatchGraceMinutes >= 0)`.

**Telemetry:** `core/.../model/telemetry/EventType.kt` — add `ORPHAN_STILL_OPEN`, `ORPHAN_MARKED_CLOSED_NO_OUTCOME` (free-form string constants).

## Implementation order
1. Part 1 mark-to-window-end + gate rework + tests (isolated, no runtime risk) → re-run `:app:exitBacktest` to confirm the gate is now satisfiable on grid (honest fixed numbers).
2. Part 2 reconciler reorder + match-predicate fix + orphan-policy + zero-equity defer.
3. Config env-mapping + telemetry constants.
4. Tests for Part 2.

## Risks / edge cases
- Closed-PnL fetch is `limit=50` (`BybitTradeExecutorImpl.kt:133`) — fine at current cadence; paginate later if trade frequency rises.
- Symbol/side match can be ambiguous after rapid close/reopen — closed-PnL-first mitigates.
- Grid backtest stays edge-blind (no entry edge); the honest gate still requires signal-conditioned entries for the real verdict. Numbers will shift materially after marking — re-baseline in the ledger.
- No DB schema change (decision_outcomes table unchanged; SchemaUtils behavior preserved). No new Bybit DTOs (closed-PnL/positions/tickers already exist; strict-DTO contract if any added).

## Verification
- `./gradlew :core:test :strategy:test :app:test` green (esp. updated `ExitRuleBacktestRunnerTest` + `OutcomeReconciliationWorkerTest`).
- `./gradlew :app:exitBacktest` (grid) → fixed PF now finite; verdict logic exercised and satisfiable; paste the new fixed-vs-ATR table into the ledger.
- Deploy to main (DEMO) → OBSERVE: no `ORPHAN_CLOSED` fake rows; a still-open position logs `ORPHAN_STILL_OPEN` (not closed); when a position truly closes, a REAL `decision_outcomes` row (non-zero pnl, correct exit_reason) appears.

## Operational follow-ups (operator-gated; NOT code, NOT in this loop)
- **Repair the 2 existing fake `decision_outcomes` rows** — `insertIgnore` on PK `decision_id` means code won't overwrite them. Either delete the 2 fake rows + reopen the matching decisions before the positions close, OR set `calibrationDecisionsAfter` cutoff past them. Prod DB write → **ask operator**.
- **Clear the 2 stale demo shorts** (un-wedges `same_direction`) — outward DEMO trading action → **ask operator**; do AFTER ATR is enabled so replacements use tight exits.
- The honest gate makes a **signal-conditioned** `:app:exitBacktest` the next real enable decision (38 dir-signals/symbol available; run via a local PG dump — local backtest vs prod DB is unsafe).
