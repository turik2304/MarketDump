# Loop 25 — Anti-whipsaw restraint: loss-clustering circuit breaker + close-anchored cooldown

**Status:** PLAN — co-authored Claude + Codex (xhigh, 2026-06-08). Implement via /dev next session. Paper DEMO, ENV-gated default OFF. ONE variable.

## Why (evidence)
0/8 stop-loss streak when BTC/ETH went trend→chop; the bot revenge-traded (flipped long↔short, lost both). Across 3 ultra rounds + GitHub OSS research + nof1.ai real-money LLM evidence, the battle-tested fix is **restraint**: Freqtrade `StoplossGuard` (halt after N stops in a window) + `CooldownPeriod` (no immediate re-entry). Equity impact ~1% (weekly +0.2%) ⇒ OEC-protective, not an emergency. Refs: `docs/ultra/260608-diversification-and-whipsaw/`, `docs/ultra/260608-regime-losing-streak/`.

## Design (adopts Codex's approach — reuse existing durable machinery)
Gate **OPENs only**, never exits/reversals. Two behaviours under one flag `MARKETDUMP_ANTI_WHIPSAW_ENABLED`:
1. **Per-symbol close-anchored cooldown** — after a STOP_LOSS close, block new OPENs on that symbol until `latestStop.closedAt + cooldown`. (Today's cooldown is open-anchored at `AnalysisCycleWorker.kt:364` and inert: 60m < 120m cycle. Leave it untouched; this is additive — do NOT tune `MARKETDUMP_COOLDOWN_MINUTES` in the same experiment.)
2. **Global loss-clustering circuit breaker** — when `≥ stopCountThreshold` STOP_LOSS outcomes occur within `lookback`, activate the **durable** `FallbackStateRegistry` (`FallbackTrigger.LOSS_CLUSTERING → FallbackMode.TRADING_HALTED`) until the cluster's `closedAt + cooldown`; auto-clears. `TRADING_HALTED` already blocks OPENs and **allows CLOSES** (`RiskManagerImpl.kt:202`), so close/reversal safety is preserved for free.

Cycles → wall-clock at runtime: `lookback = analysisCycleIntervalMinutes × lookbackCycles`, `cooldown = analysisCycleIntervalMinutes × cooldownCycles`.

## Key architectural facts (Codex-verified)
- `RiskManagerImpl.assess()` runs **only on the flat-symbol OPEN path** (`DecisionEngineImpl.kt:301`); held positions hit `ReversalGuard` and return before assess (`:190`). ⇒ a block in `assess()` gates only OPENs — closes/reversals untouched. **Do NOT** insert the gate before the held-position branch in DecisionEngineImpl.
- `DecisionOutcome` has **no `symbol`** (`DecisionOutcome.kt:16`) and must not gain one (old JSON would fail strict decode) → resolve via `DecisionRepository.findById(decisionId)`.
- `DecisionOutcomeRepository` only has `findSince` (`Repository.kt:84`) — query `findSince(now-lookback)`, filter `STOP_LOSS`, resolve symbols via `findById`. `findSince` scans recent outcomes — fine at current volume; add a by-reason query later only if hot.
- `FallbackStateRegistry` is durable + survives restart (`:39`, started in `Application.kt:53`); `recordOutcome` already recomputes loss fallbacks — natural hook.
- `runCycleSafe` records the heartbeat **before** the cycle body (`AnalysisCycleWorker.kt:119`) → gating inside assess() is watchdog-safe.

## Changes (in order)
1. **`core/.../config/AppConfig.kt`** — `antiWhipsawEnabled=false`, `antiWhipsawStopCountThreshold=3`, `antiWhipsawLookbackCycles=4`, `antiWhipsawCooldownCycles=2`.
2. **`app/.../AppConfigLoader.kt`** — parse `MARKETDUMP_ANTI_WHIPSAW_{ENABLED,STOP_COUNT_THRESHOLD,LOOKBACK_CYCLES,COOLDOWN_CYCLES}` (existing `parsed(...)?.let{}?.takeIf{}?:base` pattern ~`:196`); validate positive; **`enabled ⇒ tradingMode=PAPER && bybitMode=DEMO`** (fail boot otherwise); log resolved line.
3. **`core/.../model/Enums.kt`** — add `FallbackTrigger.LOSS_CLUSTERING`.
4. **`strategy/.../FallbackStateRegistry.kt`** — map `LOSS_CLUSTERING → TRADING_HALTED`.
5. **`core/.../model/telemetry/EventType.kt`** — `ANTI_WHIPSAW_SYMBOL_COOLDOWN_BLOCKED`, `ANTI_WHIPSAW_GLOBAL_TRIPPED`, `ANTI_WHIPSAW_GLOBAL_BLOCKED` (string consts, no migration).
6. **`strategy/.../AntiWhipsawRestraint.kt`** (NEW) — service over `AppConfig` + `DecisionOutcomeRepository` + `DecisionRepository` + `FallbackStateRegistry` (+ optional telemetry): `onOutcome(outcome)` (arm global breaker on STOP_LOSS cluster), `symbolCooldownActive(symbol): Boolean` (per-symbol), `recompute()` (restart recovery — find latest STOP_LOSS where `closedAt+cooldown>now`; **anchor activation to `latestStop.closedAt+cooldown`, never `now+cooldown`**, so expired clusters don't re-trip).
7. **`strategy/.../RiskManagerImpl.kt`** — inject `AntiWhipsawRestraint?`; in `assess()` after the existing cooldown rule add the open-only block (per-symbol + check fallback state); in `recordOutcome()` call `onOutcome`; in `recomputeLossFallbacks()` call `recompute()`. Daily/weekly loss behaviour unchanged.
8. **`strategy/.../di/StrategyModule.kt`** — bind `AntiWhipsawRestraint`, pass into `RiskManagerImpl` (`:31` Koin pattern).

## Tests
- `RiskManagerImplOutcomeTest`: disabled → unchanged (regression); BTC STOP_LOSS blocks BTC opens for cooldownCycles, NOT ETH; TAKE_PROFIT/UNKNOWN don't arm; cooldown expires at `closedAt+duration`; cluster ≥ threshold activates global fallback; global fallback blocks OPEN, **allows CLOSE**; `recompute()` recovers an active cluster after restart; no re-trip after expiry.
- `AppConfigLoaderTest`: env parse; malformed → fallback; `enabled` outside PAPER+DEMO fails boot.

## Risks / edge cases
- `cooldownCycles < lookbackCycles` → anchor activation to `latestStop.closedAt+cooldown` (not `now+cooldown`) to avoid repeated re-trips of the same old cluster.
- Restart: durable fallback state + `recompute()` on boot close the gap (improvement over an in-memory counter).
- Existing open-anchored `cooldownMinutes` stays separate/untouched.
- Clock: `Clock.System.now()`.

## Experiment protocol
PREDICT: fewer chop re-entries → win-rate/expectancy up, drawdown↓, OEC ≥ flat. ENV ON in DEMO; observe enough closed cohort (~2 wks). KEEP if whipsaw entries drop + OEC ≥ flat, no guardrail regression; else REVERT (`_ENABLED=false`). One live experiment at a time.

## Codex review refinements (no BLOCKERS; folded in — apply during /dev)
1. **Global-breaker enforcement & telemetry placement (SHOULD-FIX, correctness).** An active global fallback is intercepted EARLIER by `DecisionEngineImpl`'s open fallback gate (`:236`) — `assess()` never sees that open. So the global breaker is enforced *for free* by `LOSS_CLUSTERING → TRADING_HALTED` at `:236`; `assess()` only needs the **per-symbol cooldown** rule. Emit `ANTI_WHIPSAW_GLOBAL_BLOCKED` in `AnalysisCycleWorker.handleDecisionResult(BlockedByFallback)` when `trigger == LOSS_CLUSTERING` (not in assess); add a test.
2. **`recompute()` query window (SHOULD-FIX).** Query from `now − (lookback + cooldown)` (not `now − lookback`) so restart recovery still finds a cluster whose latest stop is within `closedAt + cooldown` when `cooldownCycles > lookbackCycles`; then keep candidates where `latestStop.closedAt + cooldown > now`.
3. **Null decision resolution must be non-fatal (SHOULD-FIX).** `DecisionRepository.findById(decisionId)` may return null for a historical outcome — **skip with a warn/telemetry attr, never `!!`** (a guard must not become a cycle failure). Add a regression test.
4. **Filter counted stops by `tradingMode` (SHOULD-FIX).** `findSince` returns all rows; this is paper-only — count STOP_LOSS only where `outcome.tradingMode == config.tradingMode`.
5. **Enum mapping test (NICE-TO-HAVE).** `FallbackTrigger.LOSS_CLUSTERING` must be added to the exhaustive `triggerToMode` in `FallbackStateRegistry.kt:112`; test it restores as durable `TRADING_HALTED` and `isTradingAllowed(..., CLOSE)` stays true.

## Constraints
Paper DEMO; direct-to-main FLAT history (cherry-pick/squash, NOT merge --no-ff); never PR/preview (preview = PRODUCTION Bybit keys); strict DTO; no DB migration; don't touch Dockerfile build-stage heap cap; ENV-gate for instant revert. Trailers: `Powered-By: NuDev 1.0.56` + `Co-Authored-By: Claude Opus 4.8 (1M context) <noreply@anthropic.com>`.
