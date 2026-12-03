---
status: accepted
date: 2026-04-14
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-005: Signal-Driven Position Exit via Reversal Consensus

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)
**Related:** [ADR-003: Bybit API v5 Integration](003-bybit-integration.md) §11.2 (PositionManager — future) · [ADR-006: Adaptive Exit Tuning & Counterfactual Evaluation](006-adaptive-exit-tuning.md)

## 1. Context

### 1.1 Problem Statement

After ADR-003 ships, every open position exits only through Bybit's static TP/SL set at entry. There is no path for signal-driven exit — even when fresh AI analysis produces strong opposing consensus, the system cannot close until the pre-set SL triggers.

Phase 1a closed the *observation* gap: `AnalysisCycleWorker` analyzes held symbols and `DecisionEngineImpl` returns `NoAction(consideredDirection, hypotheticalEntryPrice)` when consensus flips. Reversal evidence accumulates in `non_actions`. But the *action* gap remains — `DecisionEngineImpl` only emits `OpenLong`/`OpenShort`; `CloseLong`/`CloseShort` variants exist in the sealed model and `BybitTradeExecutorImpl.openPosition()` dispatches them, but nothing produces them.

This ADR defines the **smallest exit-policy increment** that is explainable, benchmarkable, reversible, and compatible with the system's current low-data, low-trust stage. It emits `CloseLong`/`CloseShort` when a held position meets an explicit reversal condition (opposing consensus + confidence above a higher-than-entry threshold + signal persistence across N consecutive cycles + existing fallback/cooldown checks). No partial exits, no trailing-stop adjustments, no same-cycle flip — those are deferred to a later ADR when self-teaching and operator trust have enough attribution data.

### 1.2 Cost of Inaction

- **Capital risk** — A held LONG through a hard reversal absorbs the full move from entry to SL.
- **Paper-trading validation** — Sharpe and win-rate targets from ADR-001 §18 (>1.5 Sharpe, >55% win rate after 30 days) are artificially capped when the only exit path is static SL. Without this ADR, paper evaluation understates real edge.
- **Self-teaching blocked** — ADR-001 §11.5 signal calibration needs labeled outcomes. Close-on-reversal produces a distinct outcome label ("was the reversal real?") currently impossible to generate.
- **Phase 1a tailings** — We already pay to persist NoAction rows for reversal signals. Acting on them is marginally cheap; ignoring them is the entire reversal opportunity.
- **Operator-trust erosion** — If the system repeatedly identifies strong reversals but cannot act, the architecture starts looking internally inconsistent. Repeated visible "we saw it but couldn't do anything" entries reduce confidence in the rest of the loop.

### 1.3 Counter-cost (premature action)

Acknowledged: shipping a reversal-close policy before the entry pipeline is validated risks adding churn without proven edge. Mitigated by the shadow-mode rollout (§4.6) and explicit auto-disable criteria (§4.4).

---

## 2. Decision Drivers

1. **Smallest viable increment** — Match the action-space expansion to current learning capacity. Broader exit policies (partial TP, trailing, flip) multiply data requirements and degrade attribution; defer them until base loop is validated.
2. **Data efficiency / learnability** — Each new action variant becomes its own small-data calibration problem. A single new variant (`Close on reversal`) is the largest expansion compatible with the 50-outcome self-teaching gate (ADR-001 §11.2).
3. **Counterfactual measurability** — Reversal-close vs. static-SL-only is a clean A/B comparison on the same entry signals. Multi-leg exit policies are not — once exit timing changes, exposure and re-entry paths diverge.
4. **Operational trust / explainability** — In Phase 1–3 paper mode the operator must understand why each close happened. "Opposing consensus + confidence + persistence" is a one-line explanation; broader exit logic is multi-paragraph.
5. **Whipsaw resistance** — A single noisy opposing signal must not flip the system. Exit confidence must exceed entry confidence; signal persistence must be verifiable across cycles.
6. **No regression in risk posture** — Bybit static TP/SL remains the final safety net. Reversal close is an *earlier* exit; static SL still triggers if reversal detection fails or lags.
7. **Single-responsibility boundary** — Reversal-close is a `DecisionEngine` decision variant, not a separate orchestration component. No `PositionManager` class in this ADR.
8. **Position-state-source reliability** — The decision depends on `getOpenPositions()` reflecting actual exchange state. Reliance must be explicit; behavior must be safe under stale state.
9. **Turnover discipline** — More exit freedom increases trading frequency and fee drag. Cost is a first-class driver, not just a risk note.
10. **Auditability** — Every Close decision persists with `triggeringSignalIds`, `consensusScore`, `riskScore`, and originating `positionId`. Same audit standard as Open decisions (ADR-001 §4).
11. **Reversibility** — After a reversal close, the same symbol is eligible to re-enter in the opposite direction on a subsequent cycle if signals hold. Cooldown applies but does not permanently block.
12. **Graceful degradation with directional asymmetry** — Fallback handling for closes is *not* symmetric with opens. Risk-reducing closes should remain available under loss-trigger fallbacks; information-dependent closes must fail closed when the AI/data sources that justify them are degraded. See §4.8 for the explicit policy.
13. **Cold-start safety** — Calibration stays frozen at defaults until 50+ labeled reversal-close outcomes exist (ADR-001 §11.5 point 4 gate).

---

## 3. Options Considered

### Baseline (rejected): Do nothing — wait for full PositionManager (ADR-003 §11.2)

Keep static TP/SL only until a complete `PositionManager` (partial TP, trailing stops, multi-level exits) can be designed and built. **Rejected** because this leaves the reversal blind spot open indefinitely and starves self-teaching of exit-quality data, while the marginal cost of the narrow alternative is small.

### Option A — Inline branch in `DecisionEngineImpl`

Extend the existing Phase 1a position-aware branch. After detecting a held position with opposing consensus, check `reversalConfidenceThreshold` and `reversalConfirmationCycles` and emit `CloseLong`/`CloseShort` inline. Single edit, no new classes.

### Option B — `ReversalGuard` collaborator in `strategy` module

New class `ReversalGuard` owns reversal detection. `DecisionEngineImpl` delegates: `reversalGuard.evaluate(context, existingPosition, consensusDir, avgConfidence)` returns `Close(decision)` or `Skip(reason)`. Engine returns `Trade(decision)` on Close, existing `NoAction` on Skip. Threshold/persistence logic lives in the Guard.

### Option C — Post-engine `ReversalWorker` subscribing to event bus

New background worker subscribes to analysis-result events, filters for held-position symbols, applies the reversal rule, calls `tradeExecutor.closePosition()` directly. `DecisionEngineImpl` unchanged.

### 3.1 Comparison

| Driver | Option A (Engine branch) | Option B (ReversalGuard) | Option C (Separate worker) |
|---|---|---|---|
| **Sample efficiency** | Single decision variant added; same as B. | Same as A. | Same as A. |
| **Counterfactual evaluability** | Strong — same entries, only exit toggled via flag. | Strong — same. | Weakened — separate code path; harder to A/B with `reversalEnabled` toggle alone. |
| **Operator review burden** | Inline branch reads in context with existing engine code. | Standalone class; clearest review surface. | Separate worker; operator must trace event flow + worker state. |
| **Explainability** | Engine reason string includes reversal info. | Same; Guard returns structured `Skip(reason)`. | Worker logs separate from decision audit trail. |
| **Whipsaw resistance** | Inline checks. | Same checks, isolated; easier to unit-test. | Workable but threshold config now in two components. |
| **No risk regression** | None. | None. | None — but race risk if worker closes while Engine is mid-evaluation. |
| **Single-responsibility** | Engine does entry consensus + reversal exit. | Cleanest split. | Violates "no PositionManager" — this IS one. |
| **Position-state dependence** | Reads `context.openPositions` snapshot. | Same. | Worker has its own snapshot; divergence possible. |
| **Turnover sensitivity** | Same threshold control as B and C; identical churn behavior. | Same. | Same. |
| **Fee drag** | Identical (same close decisions emitted). | Identical. | Identical. |
| **Cost (provider calls)** | Zero added (reuses Phase 1a analysis). | Zero added. | Zero added. |
| **Auditability** | Existing `DecisionRepository.save()`. | Same — Guard returns `TradingDecision`. | Requires new audit path; `closePosition()` returns `ExecutionResult`, not a persisted decision. |
| **Reversibility** | Cooldown applies; next cycle re-eligible. | Same. | Same, but worker must not race the cycle loop. |
| **Graceful degradation** | Existing `isTradingAllowed()` gate. | Guard inherits Engine's fallback checks. | Worker needs duplicated fallback plumbing. |
| **Cold-start safety** | Defaults frozen until 50 outcomes. | Same. | Same. |
| **Blast radius** | Tightly scoped to engine logic. | Tightly scoped to Guard + engine delegation. | Wider — worker lifecycle, subscription, race surface. |
| **Ease of rollback (kill switch)** | Single config flag in engine. | Single config flag in Guard. | Stop the worker; harder if bug is in subscription wiring. |
| **Cycle cadence sensitivity** | Persistence check uses cycle count, not wall-clock; cadence-agnostic. | Same. | Same. |
| **Testability** | Branch inside larger class. | Unit-testable in isolation. | Needs EventBus + coroutine mocks. Highest setup cost. |
| **Phase 2 migration** | Lift branch into future `PositionManager`. | Cleanest — rename/subset into `PositionManager`. | Already Phase 2-shaped but contradicts scope. |

---

## 4. Decision

**Option B — `ReversalGuard` collaborator in the `strategy` module.**

Rationale: identical runtime behavior to Option A with a cleaner test surface and a natural seam for the future `PositionManager` migration (ADR-003 §11.2). Option C is rejected for blast-radius and audit-trail concerns.

### 4.1 Reversal rule

A Close decision is emitted when ALL of:

1. Position exists for the symbol
2. Consensus direction opposes the position's side
3. Average agreeing-provider confidence ≥ `reversalConfidenceThreshold` (default `0.75`)
4. Opposing consensus held for `reversalConfirmationCycles` consecutive cycles (default `1`) — checked by `AnalysisResultRepository.findRecent(symbol, limit = N)` inspecting recent signal directions
5. `reversalEnabled = true`
6. `reversalShadowMode = false` (otherwise: persist a hypothetical close, do not execute — see §4.6)
7. Cooldown and eligibility checks pass; fallback checks apply per the directional policy in §4.7 (closes are NOT symmetric with opens)

### 4.2 Config added to `AppConfig`

```kotlin
val reversalConfidenceThreshold: Double = 0.75,  // strictly higher than minAverageConfidence (0.60)
val reversalConfirmationCycles: Int = 1,          // consecutive cycles of opposing consensus
val reversalEnabled: Boolean = true,              // master switch (kill the whole feature)
val reversalShadowMode: Boolean = true,           // detect-but-don't-execute (default for first rollout)
val reversalChurnLimitPerWeek: Int = 6,           // auto-disable trigger (§4.4)
```

No changes to `TradeExecutor` or `BybitTradeExecutorImpl` — `openPosition(decision)` already dispatches `CloseLong`/`CloseShort` variants. `RiskManagerImpl` and the `RiskManager` interface receive a small additive change to support directional fallback gating (see §4.7).

### 4.3 Persistence-based confirmation (not time-based)

We intentionally reject a flat `minimumHoldMinutes`. Time is the wrong abstraction:

- A 20-minute-old position with a genuinely strong reversal should close fast; crypto doesn't wait.
- At 4h default cycles, any flat minute threshold below 240 is a no-op anyway.
- A 4h-old position and a 40-minute-old position face the same risk model.

Signal persistence across cycles answers the actual risk question ("was the reversal real?") and adapts automatically to whatever cycle cadence is configured. We acknowledge persistence-across-cycles is "time in disguise" — but it is *cycle-bound* time, which scales with operator-controlled cadence and with the cost of producing each signal. Wall-clock time does neither.

### 4.4 Fallback criteria — automatic disable

Reversal close auto-disables (sets `reversalEnabled = false` and emits an alert) if any of the triggers below fire within a **rolling 7-day window AND meets a minimum sample size**. Sample minimums prevent tripping on noise from regime-specific micro-windows.

| Trigger | Threshold | Minimum sample |
|---|---|---|
| Churn | More than `reversalChurnLimitPerWeek` (default 6) close-then-reopen cycles on the same symbol | At least 3 distinct close events |
| Performance | Fee-adjusted realized P&L on reversal-close trades worse than static-SL-only baseline (replayed on same entries) by >1% portfolio | At least 10 closed reversal trades |
| Provider disagreement | Provider agreement rate drops below 50% during HIGH_VOLATILITY regime | At least 20 reversal evaluations in the regime |
| Data degradation | `DEGRADED_DATA` fallback active >24h cumulative in window | N/A — time-only |
| Late close rate | More than 25% of close decisions arrive after the position was already closed by Bybit TP/SL (`late_close` log) — indicates `openPositions` snapshot is too stale to trust | At least 12 close decisions emitted |

When auto-disabled, a follow-up task to either write ADR-006 (richer exit policies) or remove reversal-close code entirely must be created within 14 days.

### 4.5 Migration clause

If reversal close survives the auto-disable conditions and produces net-positive outcomes over 50+ labeled trades during paper evaluation, it remains enabled into the live trading phase. Promotion to live trading follows the autonomy phases in ADR-001 §10.1.

- **Decision date**: Paper-trading review after 30 days (ADR-001 §16 Phase 3 milestone)
- **Owner**: Architecture decision-maker

### 4.6 Rollout phases

Reversal close ships in four phases gated by autonomy phase (ADR-001 §10.1). Each phase requires BOTH a time minimum AND an event-count minimum before promotion — promotion on time alone risks generalizing from a regime-specific sample.

| Phase | Mode | `reversalShadowMode` | `reversalEnabled` | Promotion gate (BOTH required) |
|---|---|---|---|---|
| Shadow | PAPER_SUPPORT | `true` | `true` | At least 14 days AND at least 20 hypothetical closes across at least 3 distinct symbols |
| Active paper | PAPER_SUPPORT | `false` | `true` | At least 30 days AND at least 50 actual closes; auto-disable conditions §4.4 active |
| Supervised live | SUPERVISED_LIVE | `false` | `true` | At least 30 days AND at least 50 successful operator-approved closes |
| Full auto | FULL_AUTO | `false` | `true` | Daily summary review |

In **shadow mode**, Guard returns `Skip(reason = "shadow_mode_close_X")` and additionally writes a `NonActionRecord` with `consideredDirection = closeDirection` and `rejectionReason = "shadow_close: <conditions>"`. This builds the labeled dataset for §4.4 baseline replay without exchange exposure.

In **supervised live**, `RiskManagerImpl.assess()` for Close decisions returns `requiresManualApproval = true` regardless of position size — operators must approve every reversal close until 50 successful closes accumulate.

### 4.7 Fallback policy — directional asymmetry

Close decisions and Open decisions react differently to fallback states. Symmetric blocking ("if can't open, can't close") would trap the system in positions it wants to exit precisely when conditions are worst.

| Fallback state | Open allowed? | Close allowed? | Rationale |
|---|---|---|---|
| `NORMAL` | Yes | Yes | Default. |
| `TRADING_HALTED` (daily/weekly loss exceeded) | No | **Yes** | Closes are risk-reducing — blocking them deepens the loss that triggered the halt. |
| `FROZEN_POLICY` (insufficient outcomes / calibration drift) | No | **Yes** | Closes use defaults, not learned thresholds; fail-safe to allow exit. |
| `RISK_ONLY` (AI providers unavailable) | No | **No** | Reversal close is information-dependent on AI consensus. Without providers there is no reversal signal to act on. Static SL remains the safety net. **v2 note (2026-07-10): this row is committee-mode-specific.** Under `MARKETDUMP_DIRECTION_SOURCE=TREND` the reversal signal is provider-free (slope flip via the source-neutral `DirectionResolution.reversalEligible`), so a provider outage neither triggers nor justifies this state — the cycle worker explicitly deactivates a stale durable `AI_PROVIDERS_UNAVAILABLE` fallback on entering trend mode. |
| `ALERT_ONLY` (exchange incident) | No | No | All execution paths are unsafe; positions ride out the incident with static SL. |
| `DEGRADED_DATA` (Santiment unavailable) | Yes (raised threshold) | Yes (raised threshold) | Reversal threshold raises to `degradedModeMinConfidence` (0.8) just as entry threshold does. |
| `LIVE_UNDERPERFORMS_PAPER` | No | Yes | Same rationale as TRADING_HALTED — closes are risk-reducing. |

`RiskManager.isTradingAllowed(symbol)` is currently boolean; this ADR requires extending it with a directional parameter:

```kotlin
suspend fun isTradingAllowed(symbol: String, action: TradeAction = TradeAction.OPEN): Boolean
// where TradeAction = OPEN | CLOSE
```

Backward-compatible: existing callers that don't pass `action` get the OPEN default and behavior unchanged.

### 4.8 Flow

```mermaid
sequenceDiagram
    participant Worker as AnalysisCycleWorker
    participant Engine as DecisionEngineImpl
    participant Guard as ReversalGuard
    participant AnalysisRepo as AnalysisResultRepository
    participant Risk as RiskManagerImpl
    participant Executor as BybitTradeExecutorImpl
    participant Repo as DecisionRepository
    participant NonAction as NonActionRepository

    Worker->>Engine: evaluate(DecisionContext with openPositions)
    Engine->>Engine: consensus check, confidence check
    Engine->>Engine: find existingPosition for symbol
    alt position exists
        Engine->>Guard: evaluate(context, position, consensusDir, avgConf)
        Guard->>AnalysisRepo: findRecent(symbol, limit = N)
        AnalysisRepo-->>Guard: recent analyses
        alt same direction OR below threshold OR confirmation not met
            Guard-->>Engine: Skip(reason)
            Engine-->>Worker: NoAction(consideredDirection, hypotheticalEntryPrice)
        else reversal passes all gates AND shadowMode = true
            Guard->>NonAction: save(consideredDirection = close, reason = "shadow_close")
            Guard-->>Engine: Skip(reason = "shadow_mode")
            Engine-->>Worker: NoAction
        else reversal passes all gates AND shadowMode = false
            Guard->>Guard: build CloseLong or CloseShort with positionId
            Guard-->>Engine: Close(decision)
            Engine-->>Worker: Trade(decision)
            Worker->>Repo: save(decision)
            Worker->>Executor: openPosition(decision) (dispatches Close variant)
            Executor-->>Worker: ExecutionResult
            Worker->>Risk: setCooldown(symbol)
        end
    else flat
        Engine->>Engine: normal entry path (unchanged)
    end
```

---

## 5. Consequences

### 5.1 Positive

- Closes the reversal blind spot. Held positions exit on strong opposing signal instead of wearing the full move to static SL.
- Unblocks self-teaching for exit quality: `DecisionOutcome` records on reversal-close trades are distinct from TP-hit and SL-hit trades.
- Keeps `BybitTradeExecutorImpl` and `TradeExecutor` interface untouched. Only `RiskManager.isTradingAllowed(...)` gets a small additive parameter (see §4.7) — backward-compatible via default value.
- `ReversalGuard` gives the future PositionManager (ADR-003 §11.2) a clean seam.
- Directionally asymmetric degradation (§4.7): risk-reducing closes remain available under loss-trigger fallbacks; information-dependent closes fail closed when AI providers are unavailable. Costs a small additive change to `RiskManager.isTradingAllowed`; gains the ability to exit positions during halts.
- Shadow-mode phase produces baseline data with zero execution risk before any real close fires.

### 5.2 Risks accepted

- **Whipsaw risk** — Mitigation: confidence threshold 0.75 (vs 0.60 entry) plus signal-persistence guard. Operator escalation: raise `reversalConfirmationCycles` to 2 during observed chop. Logged in `DecisionOutcome.exitReason = SIGNAL_REVERSAL`.
- **Fee drag and slippage** — Each close-then-reopen pair pays 2× taker fees plus slippage. In choppy regimes this can erode signal edge faster than the avoided-loss benefit accrues. Mitigation: `reversalChurnLimitPerWeek` auto-disable + monthly fee tracking.
- **Provider-call cost amplification** — Reversal closes lead to fresh entries in subsequent cycles → more provider calls. Bounded by `reversalChurnLimitPerWeek`.
- **Race with Bybit static TP/SL** — Bybit may close the position via TP/SL while a reversal-close decision is in flight. The decision then arrives at a flat symbol. Mitigation: `BybitTradeExecutorImpl.openPosition()` for Close variants verifies position exists at REST source-of-truth before dispatch; if no position, returns `ExecutionResult(REJECTED, "position no longer open")`, which we log as `late_close` for evaluation purposes.
- **Stale `openPositions` mid-cycle** — Cycle snapshots positions at start; if exchange state changes during the cycle (external close, liquidation), the engine reasons about a stale view. Mitigation: cycle duration is bounded (~minutes), `Position.markPrice` is fresh enough for the threshold check, and the late-close detection above catches the divergence.
- **Attribution ambiguity** — A trade closed early on reversal might have recovered. Was the entry bad, the reversal signal bad, or the close timing bad? Mitigation: `NonActionRecord.hypotheticalOutcomePercent` and `DecisionOutcome.benchmarkReturnPercent` record counterfactuals post-facto via a price-walker job (already on the roadmap).
- **Baseline replay validity** — §4.4 P&L comparison vs static-SL-only assumes the same entries with toggled exit. In reality, once exit timing changes, exposure and re-entry timing diverge, so the replay is approximate. Mitigation: report both raw replay and "first-trade-only" variants in the 30-day review.
- **Same-cycle reversal-reopen gap** — A Close in cycle N cannot produce an Open in the same cycle. Opposite-side re-entry happens at cycle N+1 earliest. Accepted: same-cycle flip is explicitly out of scope.
- **Cold-start bias** — `reversalConfidenceThreshold = 0.75` is a guess. Until 50+ outcomes exist, self-teaching cannot adjust it. Mitigation: shadow-mode phase produces hypothetical outcomes; review after 20 hypothetical closes.

### 5.3 Testing strategy

1. **Unit tests on `ReversalGuard`** — Table-driven: same-direction skip, below threshold skip, confirmation not met skip, shadow-mode skip with NonActionRecord write, full pass produces Close.
2. **Integration test on `DecisionEngineImpl`** — Position-aware branch routes correctly between Guard invocation and existing NoAction path. Close decisions populate `positionId` from `openPositions`.
3. **Shadow-mode dry-run (Phase 1)** — 14 days minimum. Verify hypothetical closes are recorded, no execution attempts, NonAction rows queryable for §4.4 baseline analysis.
4. **Active-mode paper run (Phase 2)** — 30 days. Auto-disable conditions §4.4 active. Confirm no churn-storm, no race-with-TP/SL anomalies, fee tracking works.
5. **A/B comparison at 30-day review** — Replay same entries with `reversalEnabled = false` baseline. Compare Sharpe, max drawdown, win rate, fee-adjusted P&L.
6. **No new executor tests needed** — `BybitTradeExecutorImpl.openPosition(CloseLong)` already tested via existing Bybit integration suite. Add one test for "Close decision against flat position returns REJECTED + late_close log."

### 5.4 Architecture quality assessment

| Quality | Type | Assessment |
|---|---|---|
| Explainability | Structural | High. Single-line reason: "consensus flipped + confidence + persistence". Operator-readable. |
| Evolvability | Structural | High. `ReversalGuard` is the seam where partial exits, trailing stops, and `ReversePosition` will land in ADR-006. |
| Testability | Structural | High. Guard is unit-testable in isolation; rule is deterministic given inputs. |
| Operability | Operational | High. Two kill switches (`reversalEnabled`, `reversalShadowMode`) + auto-disable; no restart required. |
| Observability | Operational | Medium. Existing decision/non-action persistence covers attribution; need new metric for `reversal_close_rate` and `late_close_rate`. |
| Robustness under degraded data | Operational | Medium. Inherits engine-level degraded-data threshold raise; provider-disagreement auto-disable adds protection. |
| Fault tolerance | Operational | High. Race with Bybit TP/SL handled via REST source-of-truth check; failed close still has static SL as final safety net. |

### 5.5 Security and compliance notes

- More automated exits mean more authenticated exchange actions per day. Stays within Bybit rate limits at default cadence; monitor as cadence tightens.
- More trade events mean more audit and tax-record volume. Acceptable within paper trading; revisit before live trading.
- Position context is sent to AI providers as part of `AnalysisContext.openPositions`. ADR-001 §7.3 already flags prompt-data sensitivity; ADR-005 inherits it. Position metadata (symbol, side, size, entry price, mark price) is exposed to all analysis providers.
- **Vendor data-handling policy (live-trading prerequisite)**: Reversal close depends *directly* on live position state being sent to external AI providers in every cycle while a position is held. Before live trading, a written governance note must specify which providers are acceptable for position-bearing prompts, what their data-retention terms are, and whether prompt logging by the vendor is contractually disabled. This is stricter than ADR-001 §7.3's general note because closes are now operationally driven by the same data flow.

---

## 6. Implementation Status

| Component | Status |
|-----------|--------|
| `DecisionEngineImpl` position-aware branch (Phase 1a) | ✅ Implemented (commit `f6297c8`) |
| `ReversalGuard` (Phase 1b) | ✅ Implemented (commit `fb7d412`) |
| Directional fallback policy §4.7 in `RiskManagerImpl` | ✅ Implemented (Phase 1b) |
| Outcome capture for §4.4 baseline replay (Phase 2a) | ✅ Implemented (`b0f576c` — `OutcomeReconciliationWorker`); capture hardened C.P0′→C.P1 (`84702d9`→`00169e6`, see ADR-003 §11.4) |
| Volatility-adaptive (ATR) exits + backtest gate (C.P0) | ✅ Shipped (`b55ced6`, enabled DEMO) — geometry & tuning policy in [ADR-006](006-adaptive-exit-tuning.md) |
| NonAction counterfactual scoring / OPE-lite (B.P0′) | ✅ Shipped (`acd2754`) — see [ADR-006](006-adaptive-exit-tuning.md) §4.5 |
| Auto-disable triggers §4.4 (5 triggers + `reversalChurnLimitPerWeek`) | 🔲 Phase 1c |
| Multi-cycle confirmation (`reversalConfirmationCycles > 1`) | 🔲 Phase 1c |
| Shadow → Active paper promotion (§4.6) | 🔲 Pending: 14 days + 20 hypothetical closes across 3 symbols |

---

## 7. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Should `reversalConfidenceThreshold` be regime-aware (e.g., lower in HIGH_VOLATILITY)? | Deferred — per [ADR-006](006-adaptive-exit-tuning.md) §4.3, no regime/dynamic conditioning until ≥50 outcomes per bucket |
| 2 | Can `ReversalGuard` reuse `SignalCalibrationRepository` for threshold calibration? | Deferred — needs 50+ outcomes |
| 3 | Should `reversalConfirmationCycles` default to 2 instead of 1 for live trading? | Open — paper data should decide |
| 4 | How to label a close as "correct" vs "premature"? | [ADR-006](006-adaptive-exit-tuning.md) created (2026-06-04); exit-quality objective = net risk-adjusted R-multiple (§4.4) |
| 5 | Alternative: stop-tightening on reversal instead of full close? | Deferred — different decision surface, potentially lower-churn; candidate for the [ADR-006](006-adaptive-exit-tuning.md) §4.6 sweep |
| 6 | Exit-quality metrics in `metrics.yaml` (reversal close rate, late close rate, churn rate) — own ADR or lift into ADR-001 §10.2? | Open |
| 7 | HIGH_VOLATILITY regime classifier is referenced by the §4.4 disable trigger but not formally defined; if the detector is immature, this trigger is under-specified. Should the trigger fall back to a simpler ATR-based threshold? | Open — confirmed still a placeholder (2026-06-04); prerequisite for any dynamic exits ([ADR-006](006-adaptive-exit-tuning.md) §7 #2). `MarketStructure.volatilityPercent` is measured but not yet wired to exits |

<!-- nudev: 1.0.23 | skill: adr | model: claude-opus-4-6 | revised 2026-06-04 by claude-opus-4-8: ADR-006 cross-links + C.P0/B.P0′ status -->

---

## Addendum (2026-07-28, Loop 38)

**Implementation-status note (dated; history above unmodified):** the `DEGRADED_DATA` row in the §"reversal eligibility" table claims the reversal threshold raises to `AppConfig.degradedModeMinConfidence` (0.8). That field was **never implemented** (no code ever read it) and was removed in the Loop-38 dead-code cleanup — the described raised-threshold behavior does not exist in the live system.
