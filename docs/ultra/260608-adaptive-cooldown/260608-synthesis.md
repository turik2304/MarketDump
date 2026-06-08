# Ultra DeepThink — Flexible / Adaptive Anti-Whipsaw Cooldown (3-way reconciliation)

**Date:** 2026-06-08 · **Question:** the Loop 25 cooldown is a fixed duration — should we make it flexible/adaptive (AI-prompt-driven, or other decision-based sizing)?
**Providers:** Codex (`--effort xhigh`, 425s) · Gemini · Claude (own research + Explore + data-digger + web)

---

## TL;DR — unanimous

1. **AI-chosen cooldown duration: NO** (as a live actuator). The breaker exists to be a *deterministic external governor* on an LLM stack that overtrades chop (nof1/Alpha Arena: 4/6 frontier LLMs lost real money, 25–30% win rates, overtrading the killer). Letting that same LLM set its own lockout is the self-regulation paradox ("fox guarding the henhouse"). It also adds non-determinism, latency, $ cost, action-bias, and **destroys OEC attribution**. Defensible only as *shadow/advisory metadata*, never as the actuator — and it must never clear or shorten an active protection.
2. **Best adaptive form = capped, deterministic exponential backoff on consecutive losses** (the circuit-breaker / network-backoff analogue; native to Freqtrade-style protections). Uses only our own realized equity curve — zero new market data, no new indicator, no overfit surface.
3. **But NOT NOW.** Loop 25 (fixed cooldown) was just enabled with **zero post-enable outcomes**. Swapping fixed→adaptive now would change two things at once and invalidate the experiment. Adaptive is a *future loop*, gated on the fixed cooldown first proving insufficient, and must be **offline-validated** before shipping.

---

## Consensus findings (all three agree)

- **Reject AI-driven cooldown as live control.** Governor paradox + attribution loss + cost/latency + action bias. (Codex: "reject as live control … defensible only as shadow/advisory metadata, never the actuator." Gemini: "fox guarding the henhouse … defeats the purpose." Claude: the cooldown's value is precisely that the model *cannot* override it.)
- **Exponential backoff on consecutive losses is the strongest deterministic adaptive candidate.** Capped/clamped, monotonic (never shorten an armed halt), resets on a win.
- **Don't ship adaptive yet** — one-variable-per-loop + predict-before-measure. Measure the fixed cooldown first.
- **Existing offline harnesses CANNOT validate a cooldown.** `ExitRuleBacktestRunner` / `ExitSweepRunner` / `ExitRatchetBacktestRunner` are *exit-geometry* simulators over a fixed entry set (`simulate()` is stateless per-entry, `ExitRuleBacktestRunner.kt:398`). A cooldown gates *entries*, so validation needs a NEW stateful, time-ordered **decision-stream replay** that counterfactually drops blocked opens. Public klines alone are insufficient.
- **Architecturally cheap when the time comes.** `FallbackStateRegistry.activate(trigger, durationMs)` already takes arbitrary millis and persists an arbitrary `expiresAt` (`FallbackStateRegistry.kt:55`, `FallbackStatesTable.expiresAt`), restart-safe. No DB migration needed; telemetry EventTypes are string-backed.

## Divergent emphasis (compatible, not contradictory)

| Topic | Gemini | Codex | Claude |
|---|---|---|---|
| Framing of the 0/8 streak | "8 trades is **statistical noise**, ~1% DD — accept the chop; bolting on adaptive AI cooldowns = strategy thrashing" | Measured: sequence it with explicit metrics & gates | Agree it's regime chop, not a bug; adaptive is *conditional*, maybe never needed |
| Vol/ATR-scaled cooldown | Counter-intuitive — high ATR often precedes the strongest breakout; could lock out the fat tail | Weaker — volatility belongs in **sizing**, not wait-duration (Moreira & Muir; AQR) | Same; and ATR isn't even reachable at the restraint layer without new plumbing |
| Win-reset semantics | Reset consecutive count to 0 on 1 win | Use `findSince` (all outcomes), not `stopLossesSince`, so wins reset the streak | Confirmed: streak not tracked today; derivable via `findSince` + per-outcome symbol resolve |

## Unique insights

- **Codex:** concrete success metrics for the measure phase — OEC, STOP_LOSS cluster recurrence, **max consecutive stops**, blocked-open count, **missed-winner OPE** (offline policy eval), post-expiry re-loss rate. Promote adaptive only if it beats fixed on **paired net-R with CI lower bound > 0** and no worse drawdown. When adaptive: query history with `lookback + maxCooldown` (not fixed cooldown), allow same-anchor extension only if computed expiry is *later*.
- **Gemini:** the honest over-engineering warning — trend systems routinely run 35–40% win rates, so 8-loss streaks are mathematically guaranteed over large N; a 1% paper drawdown is far from the 3%/7% caps.
- **Claude (code):** consecutive-loss streak is **not** tracked today (only a windowed count via `clusterCountEndingAt`); `DecisionOutcome` carries **no symbol** (resolved via `DecisionRepository.findById`); `MarketRegime` is hardcoded `UNKNOWN` (`OutcomeReconciliationWorker.kt:300`), so regime-scaling would require building+validating a classifier first (a second variable, overfit-prone).

---

## Deterministic adaptive ranking (consensus order)

1. **Fixed cooldown now** — preserves the active experiment. *(do this)*
2. **Capped exponential backoff on consecutive losses** — best future adaptive candidate.
3. **Volatility/ATR-scaled** — weaker; vol → sizing, not wait-time; risks locking out breakouts.
4. **Regime/Choppiness-scaled** — premature; `MarketRegime` not a validated live classifier; adds a second variable.
5. **Condition/event-based resume** ("re-enter when the stopping setup is invalidated") — elegant but is really a new market-state model, not a cooldown tweak.
6. **AI-chosen duration** — reject as actuator.

## If/when adaptive (future loop) — design sketch

- New mode flag, default off/`fixed`: `MARKETDUMP_ANTI_WHIPSAW_COOLDOWN_MODE=fixed|loss_backoff`, plus `MARKETDUMP_ANTI_WHIPSAW_MAX_COOLDOWN_CYCLES` (hard ceiling) and `MARKETDUMP_ANTI_WHIPSAW_BACKOFF_MULTIPLIER`.
- Duration becomes a clamped function in `AntiWhipsawRestraint`: `base * min(multiplier^(consecutiveStops-1), maxMultiplier)`, ceiling at `maxCooldownCycles`.
- **Monotonicity:** never shorten an already-armed `LOSS_CLUSTERING` halt; allow extension only when the recomputed expiry is later (same-anchor). Enforce at the registry boundary.
- Derive `consecutiveStops` at runtime from `findSince(now - (lookback + maxCooldown))` (wins reset the streak); **no new `DecisionOutcome` fields** — surface via telemetry attrs (e.g., `ANTI_WHIPSAW_COOLDOWN_EXTENDED { consecutiveStops, durationCycles }`).
- ENV-gated instant revert; heartbeat-safe; watchdog-supervised (Loop 20); strict DTOs; no DB migration.

## Sequencing (the loop)

1. **Run fixed Loop 25 unchanged** (current state).
2. Measure: OEC, cluster recurrence, max consecutive stops, blocked-open count, missed-winner OPE, post-expiry re-loss rate.
3. Gate: require ≥ ~50 post-Loop25 outcomes (or ~30+ blocked opportunities with forward OPE) before adaptive work.
4. Build the **paired decision-stream replay** (sources `AnalysisResultRepository` entries + `decision_outcomes`, threads cooldown state, drops blocked opens, re-scores net-R). This is the offline-validation gate.
5. Promote adaptive **only if** it beats fixed on paired net-R (CI lower bound > 0) with no worse drawdown/cluster recurrence — else stay fixed.

**Bottom line:** adaptive cooldown is a *good idea, wrong time*; the AI-driven variant is a *wrong idea* (as an actuator). Keep the governor deterministic; measure the incumbent; if the data demands it, add capped exponential backoff — offline-validated, one variable, ENV-gated.
