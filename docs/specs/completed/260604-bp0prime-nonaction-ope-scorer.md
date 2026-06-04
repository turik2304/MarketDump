# B.P0′ — NoAction counterfactual scorer + OPE-lite (Loop 18)

**Status:** RECONCILED v2.1 (Codex reconcile + ship-review folded in) · **Date:** 2026-06-04 · **Mode:** paper (DEMO) · **Class:** eval-only infra

## Changes from the Codex reconcile (v1→v2)
- **P0-1 (lookahead):** pre-entry ATR candles must be filtered `c.start + atrIntervalMs <= t` in code — `KlineProvider.endTimeMs` only bounds returned rows; Bybit confirms against *response* server-time, not the decision instant (`KlineProvider.kt:28-36`, `BybitKlineProvider.kt:42-49,73-89`, `AtrExitPlanner.kt:81-86`). The runner already does this for signal entries (`ExitRuleBacktestRunner.kt:300-304`).
- **P0-2 (horizon leak / boundary):** candle `timestamp` is the candle START (`MarketEvent.kt:86-98`). Query path with `startTimeMs = t` (not `t+1ms`) and filter `c.start >= t && c.start + pathIntervalMs <= t+horizon` (+ `c.confirmed`). Drop the `t+1ms`.
- **Reuse = Option A:** the worker instantiates `ExitRuleBacktestRunner(config, klineProvider)` and calls its `internal` pure methods. No `ExitPathSimulator` extraction this loop.
- **Exit policy = mirror production** (not "ATR always"): use ATR iff `config.exitAtrEnabled` with the *same* unavailable-ATR fallback `DecisionEngineImpl` uses; fixed geometry when the flag is off. (`exitAtrEnabled` is currently TRUE live.)
- **Repo:** `updateOutcome` gains `reviewedAt`; add `markReviewed(id, reviewedAt)` so terminally-unscoreable rows don't get retried every cycle until maxAge (queue-starvation fix).
- **Guardrails:** worker constructor must NOT accept `TradeExecutor` or `BybitRestClient`; do NOT add this worker to any `/readyz` readiness gate (eval worker; model after `TelemetryRetentionWorker`); NaN-guard the summary when `scored=0`.
- **v2.1 (ship-review P1s):** define `pathLimit = ceil(horizonMs/pathIntervalMs)+slack` capped at exchange max 1000 (else only the window tail is fetched → missed early touches); OPE SQL filters **scored** rows (`hypothetical_outcome_percent IS NOT NULL` — terminal skips set `reviewed_at` but leave percent NULL); **primary-interval ATR only** — `atrPlanFor` builds a single-interval snapshot (`:357-360`), so primary-unavailable rows are terminal-skipped (`atrPrimaryUnavailable`), not fixed-substituted (keeps Option A's single-interval behavior; the rare multi-interval fallback `AtrExitPlanner.kt:78-93` is a documented v1 gap).

## Context
Every rejected trade ("NoAction") is recorded as a `non_actions` row with its would-be entry — **57 rows accumulated (05-29 → now), all `hypothetical_outcome_percent = NULL`**. Recording is live (`AnalysisCycleWorker.kt:346-367` → `NonActionRecord{id, timestamp, symbol, consideredDirection, rejectionReason, signalConfidence, hypotheticalEntryPrice}`). The scoring half was never built: `NonActionRepository.updateOutcome/findRecent` have **no callers**. Now that taken-trade capture is correct + proven (C.P0′→C.P1; 12 outcomes, +619 USDT paper), we measure the symmetric question: **were the trades the 0.6 consensus gate REJECTED worth taking, under our own exit policy?**

## Goal
A periodic worker that, per matured unscored `non_actions` row, simulates the would-be trade under the **current production exit policy** over real forward klines (lookahead-free), backfills `hypothetical_outcome_percent` + `reviewed_at`, and emits a per-cycle OPE-lite aggregate (mean rejected-trade value, % profitable, ambiguity rate). Rejected-vs-taken "regret" is then a read-only OBSERVE SQL over the two populated columns. **Measures only — no gate/exit/trading change.**

## Non-goals / deferred
- **No gate/exit/trading change.** Worker never touches `TradeExecutor`, never places an order, never alters the 0.6 gate or ATR exits. Reads klines (public market data) + reads/writes `non_actions` only.
- Formal OPE (IPS / doubly-robust reweighting): **deferred** — v1 is the realized counterfactual value under the production exit policy, sufficient to spot a mis-tuned gate.
- Per-symbol kline-window batching: **deferred** (optimization; universe + backlog are tiny).
- `ExitPathSimulator` extraction: **deferred** to a second caller (Option A now).
- No DB schema change (columns + table exist). No DTO touched.

## Design

### A. Reuse (Option A) — no extraction
Worker holds `private val sim = ExitRuleBacktestRunner(config, klineProvider)` and uses its `internal` pure methods (same module; constructor needs only `config` + `klineProvider`, no executor):
- `atrPlanFor(direction, entryPrice, preEntryAtrCandles): ExitPlan?` (`:357`) — production `AtrExitPlanner` verbatim.
- `fixedPlanFor(direction, entryPrice): ExitPlan` (`:366`) — production fixed +3% TP / (`maxRisk%/maxPos%`) SL.
- `simulate(direction, entryPrice, plan, path): Touch` (`:375`) — first-touch forward walk; `Touch = Tp|Sl|Both|Unresolved(mae, markPrice)`.
- `netPnlPercent(direction, entryPrice, exitPrice): Double` (`:403`) — round-trip fees + per-leg slippage.
The worker does its **own** kline fetching (so it controls the exact P0-safe windows), not the runner's private fetch.

### B. Per-row scoring (matured unscored row `r{symbol, consideredDirection=direction, hypotheticalEntryPrice=entry, timestamp=t}`)
Let `tMs = t.toEpochMilliseconds()`, `atrIntervalMs`/`pathIntervalMs` = interval→ms (numeric-minute codes; validate config intervals numeric). `horizonMs = horizonHours*3_600_000`.
1. **Maturity** (repo-enforced): only rows with `t < now − horizon`.
2. **Pre-entry ATR candles:** `getKlines(symbol, config.exitAtrInterval, limit = exitAtrPeriod + 5, category="linear", endTimeMs = tMs)` → then **filter** `preEntry = it.filter { c -> c.confirmed && c.timestamp.toEpochMilliseconds() + atrIntervalMs <= tMs }` (fully closed by `t`).
3. **Plan (primary-interval, Option A):** the runner's `atrPlanFor` builds a snapshot for `config.exitAtrInterval` ONLY (`:357-360`), so v1 scores under the **primary** ATR interval — it does NOT reproduce production `AtrExitPlanner`'s rare multi-interval fallback (`AtrExitPlanner.kt:78-93`; live builder fetches 1/5/60/240 at `AnalysisContextBuilder.kt:240-242`). Documented v1 limitation.
   - if `config.exitAtrEnabled`: `plan = atrPlanFor(direction, entry, preEntry)`; on `null` (primary interval insufficient) → **terminal `markReviewed`** (reason `atrPrimaryUnavailable`) — do NOT fabricate a fixed-exit number production may not have used; count it.
   - else (`exitAtrEnabled=false`): `plan = fixedPlanFor(direction, entry)`.
4. **Forward path:** `pathLimit = (ceil(horizonMs / pathIntervalMs) + 5).coerceAtMost(1000)` (defaults 6h/5m ⇒ 77, well under Bybit's 1000 max ⇒ one call covers the window; if a future horizon/interval would exceed the cap, that's a config error to reject in `init`). `getKlines(symbol, config.nonActionScoringPathInterval, limit = pathLimit, category="linear", startTimeMs = tMs, endTimeMs = tMs + horizonMs)` → **filter** `path = it.filter { c -> c.confirmed && c.timestamp.toEpochMilliseconds() >= tMs && c.timestamp.toEpochMilliseconds() + pathIntervalMs <= tMs + horizonMs }` (starts at/after `t`, fully closes by horizon).
5. **Simulate:** `touch = simulate(direction, entry, plan, path)`.
6. **Exit price (pessimistic tie-break):** `Tp→plan.targetPrice`, `Sl→plan.stopLossPrice`, `Both→plan.stopLossPrice` (never overstate rejected-trade value), `Unresolved→touch.markPrice`.
7. **Score:** `pct = netPnlPercent(direction, entry, exitPrice)`.
8. **Persist:** `updateOutcome(r.id, hypotheticalOutcomePercent = pct, reviewedAt = now)`.

**Skip classification (queue-starvation fix):**
- `entry <= 0` or non-directional `direction` → **terminal** `markReviewed(r.id, now)` (no scoreable trade).
- `exitAtrEnabled` AND primary-interval ATR unavailable (`atrPlanFor`=null) → **terminal** `markReviewed` (reason `atrPrimaryUnavailable`).
- path empty after a *successful* fetch on a matured row → **terminal** `markReviewed` (data genuinely absent; row would never score).
- `getKlines` **throws** → **transient**: leave row untouched (NULL) → retried next cycle.
`findUnscored` filters `reviewed_at IS NULL`, so scored + terminal-skipped rows drop out; only transient rows retry (bounded anyway by `maxAge`).

### C. Repository (`core/api/Repository.kt` + `ExposedNonActionRepository.kt`)
- **Add** `suspend fun findUnscored(maturedBefore: Instant, notOlderThan: Instant, limit: Int): List<NonActionRecord>` — `WHERE reviewed_at IS NULL AND timestamp < maturedBefore AND timestamp >= notOlderThan ORDER BY timestamp ASC LIMIT :limit`.
- **Change** `updateOutcome(id, hypotheticalOutcomePercent)` → `updateOutcome(id, hypotheticalOutcomePercent: Double, reviewedAt: Instant)` (sets both columns). No existing callers ⇒ free.
- **Add** `suspend fun markReviewed(id: String, reviewedAt: Instant)` — sets `reviewed_at` only (percent stays NULL).
- Columns already exist (`NonActionsTable.kt:14-15`); no schema change.

### D. Worker `app/.../NonActionScoringWorker.kt`
Mirror `OutcomeReconciliationWorker` lifecycle: `scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)`, `cycleMutex`, `start()` (early-return if `!config.nonActionScoringEnabled`), `while(isActive){ cycleMutex.withLock { runCycleSafe() }; delay(intervalMinutes.minutes) }`, `stop()`, `runCycleSafe()` with `heartbeat?.recordAttempt/Success/Failure(NONACTION_SCORING)` + `LoggingContext.withContext(WORKER to NONACTION_SCORING)`.
**Constructor (guardrail — exactly these):** `config: AppConfig`, `nonActionRepo: NonActionRepository`, `klineProvider: KlineProvider`, `heartbeat: WorkerHeartbeatRegistry? = null`, `telemetry: TelemetryEventLogger? = null`. **No `TradeExecutor`, no `BybitRestClient`.**
`runCycle()`: `now = Clock.System.now()`; `rows = findUnscored(now−horizon, now−maxAge, batchSize)`; per row run B.2–B.8 in `try/catch` (one bad row logs + continues). Accumulate `scored, sumPct, profitable, bothCount, terminalSkipped (incl. atrPrimaryUnavailable), transientSkipped` + per-`rejectionReason` means. Emit one `NONACTION_OPE_SUMMARY` (INFO) — **guard `scored>0`** before dividing (`avgHypotheticalPct`, `pctProfitable`, `bothRatePct`); always include the counts. Per-row `NONACTION_SCORED` (DEBUG).

### E. Config (`AppConfig` + `AppConfigLoader`, mirror `MARKETDUMP_EXIT_*`)
| field (default) | env | note |
|---|---|---|
| `nonActionScoringEnabled: Boolean = true` | `MARKETDUMP_NONACTION_SCORING_ENABLED` | eval-only ⇒ safe default true |
| `nonActionScoringIntervalMinutes: Long = 30` | `..._INTERVAL_MINUTES` | cadence |
| `nonActionScoringHorizonHours: Double = 6.0` | `..._HORIZON_HOURS` | coarse fixed evaluation horizon (≈ orphan window) |
| `nonActionScoringPathInterval: String = "5"` | `..._PATH_INTERVAL` | forward-walk interval (numeric) |
| `nonActionScoringMaxAgeHours: Double = 168.0` | `..._MAX_AGE_HOURS` | backlog reach (7d) |
| `nonActionScoringBatchSize: Int = 25` | `..._BATCH_SIZE` | rows/cycle (~2 kline calls/row) |

`init { require(...) }`: interval/horizon/maxAge/batch > 0; `horizonHours <= maxAgeHours`; path & ATR intervals are numeric. Reuse `exitAtrEnabled`/`exitAtrInterval`/`exitAtrPeriod`/`exitBacktest{Fee,Slippage}Bps`/`maxRiskPerTradePercent`/`maxPositionSizePercent`. Thread fields through `AppConfigLoader.load()`'s `base.copy(...)`.

### F. Wiring + telemetry
- **AppModule:** `single { NonActionScoringWorker(config = get(), nonActionRepo = get(), klineProvider = get<KlineProvider>(named("bybit")), heartbeat = get(), telemetry = get()) }`. (`named("bybit")` `KlineProvider` is read-only at the port — `BybitModule.kt:89`. P2 hardening option: bind the keyless `PublicKlineProvider` instead.)
- **Application.kt:** `get` + `.start()` after `selfCalibrationWorker.start()`; `.stop()` in the shutdown hook.
- **HealthWorkerNames:** add `const val NONACTION_SCORING = "nonaction-scoring"`. **Do NOT add it to any `/readyz` readiness-gating set** — verify `HealthHttpServer` staleness (`:126-132,:245-252`) does not stale-fail a disabled/idle eval worker (model after `TelemetryRetentionWorker`).
- **EventType:** add `NONACTION_SCORED`, `NONACTION_OPE_SUMMARY`.

## Tests
- **`NonActionScoringWorkerTest`** (`FakeNonActionRepo` seeding unscored rows + recording `updateOutcome`/`markReviewed`; `FakeKlineProvider` returning canned candles):
  1. path gaps through TP → +; through SL → −; `Both` candle → **stop price** → −.
  2. `Unresolved` → window-end mark (sign vs entry).
  3. **lookahead — ATR:** a pre-entry candle whose `start+atrIntervalMs > t` is **excluded** from the ATR set (stop-sizing unaffected by the forming candle).
  4. **lookahead — path upper:** a candle starting before `t+horizon` but closing after it is **excluded**.
  5. **boundary:** a candle starting exactly at `t` **is included**; the in-progress candle (start < t) is **excluded**.
  6. **unconfirmed** returned candles are dropped.
  7. immature row (`t > now−horizon`) → not returned by `findUnscored` ⇒ never scored.
  8. terminal skip (`entry<=0`; or matured row with empty path) → `markReviewed`, percent NULL, **not** retried next cycle.
  9. transient skip (`getKlines` throws) → row untouched (NULL) → retried.
  10. `reviewedAt` stamped on success; scored row excluded from next `findUnscored`.
  11. `batchSize` respected; one row throwing doesn't abort the others.
  12. `nonActionScoringEnabled=false` → no-op.
  13. SHORT vs LONG sign through `netPnlPercent` (flat round-trip slightly − from fees).
  14. **policy:** `exitAtrEnabled=false` → uses `fixedPlanFor`; `=true` → ATR (+ the verified unavailable-ATR fallback).
  15. **summary NaN guard:** `scored=0` cycle emits counts without dividing.
- **Storage `ExposedNonActionRepositoryTest`** (or extend existing): `findUnscored` honors `reviewed_at IS NULL` + both timestamp bounds + ASC + limit; `updateOutcome` sets both columns; `markReviewed` sets only `reviewed_at`.
- **Repo fakes:** update existing `NonActionRepository` fakes (e.g. `AnalysisCycleWorkerTest`) with `findUnscored`/`markReviewed`/new `updateOutcome`.
- **`AppConfigLoaderTest`:** new knobs parse from env + fall back.

## Constraints (hard)
Paper-only (DEMO) untouched (worker never trades). **Eval-only: no `TradeExecutor`, no `BybitRestClient`, no order, no gate/exit change.** Lookahead-free per the P0 filters. Pessimistic `Both→SL`. No DB schema change; no DTO touched; strict-DTO honored. Net config: ADD the `nonActionScoring*` knobs. Additive worker — existing workers/flows unchanged; not a `/readyz` gate.

## Verification
- `./gradlew :core:test :strategy:test :app:test :storage:test` green (esp. the lookahead/boundary cases + storage `findUnscored` + updated fakes) + full `:app` compile.
- After deploy (DEMO): logs show `nonaction-scoring` started + a `NONACTION_OPE_SUMMARY`; **DB: `count(*) FILTER (WHERE hypothetical_outcome_percent IS NOT NULL) FROM non_actions` climbs from 0** as the 57-row backlog drains; spot-check one scored row's sign vs its forward klines; confirm `decision_outcomes` + trading **unchanged** (no new trades from this worker; AI cadence/gate identical); `/readyz` stays ready.
- OBSERVE OPE: `SELECT avg(hypothetical_outcome_percent), count(*) FILTER (WHERE hypothetical_outcome_percent>0)::float/count(*) FROM non_actions WHERE hypothetical_outcome_percent IS NOT NULL` (scored only — terminal skips have `reviewed_at` set but percent NULL) vs taken `avg(pnl_percent)` from `decision_outcomes` → rejected-vs-taken regret. Report `count(*) FILTER (WHERE reviewed_at IS NOT NULL AND hypothetical_outcome_percent IS NULL)` (terminal-skipped) separately.

## Codex reconcile resolutions
1. Reuse: **A** (instantiate runner). 2. Tie-break: **A** (Both→SL + report `bothRatePct`). 3. Entry: **A** (recorded `hypotheticalEntryPrice`; note `NonActionRecord.timestamp` is save-time, not decision-snapshot — acceptable for v1). 4. Horizon: **A** (fixed 6h, labeled coarse). 5. Telemetry: **A** (taken-baseline stays in OBSERVE SQL).
