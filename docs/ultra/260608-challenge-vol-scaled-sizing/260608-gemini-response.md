# Gemini — raw response

> Provider ran read-only (could not write its own files); captured verbatim. Returned three proposed file blocks.

## Code analysis & the double-count
Current sizing — `PositionSizer.kt:20-23`:
```kotlin
val maxRiskUsd = portfolioUsd * (config.maxRiskPerTradePercent / 100.0)
val positionQty = maxRiskUsd / slDistance
val positionValueUsd = positionQty * entryPrice
```
`slDistance` supplied by `AtrExitPlanner.kt:69-72` when `exitAtrEnabled`. 

**Verdict: explicit volatility scaling is a redundant double-count.** Since `slDistance ∝ ATR`, `positionQty ∝ 1/ATR` — the system already buys fewer units in high vol to hold fixed 1% risk. Adding `maxRiskUsd = baseRisk*(targetVol/realizedVol)` ⇒ `positionQty ∝ 1/vol²` because realizedVol (close-to-close) and ATR (intrabar) are correlated. This violently penalizes high-vol and over-leverages low-vol chop — exactly the regime Loop 25 restrains.

> [Reconciliation note: this is correct about the *formula* but does not account for the 5% notional cap, which — given the 0.8–8% ATR clamp — **always binds**, so the `1/ATR` term does not execute today. See synthesis. — Claude]

## Findings
1. **OEC:** dollar-risk is fixed per trade, so the outcome distribution is already stabilized; explicitly vol-scaling the risk budget re-weights OEC by entry-vol, destabilizing risk-adjusted outcomes across a small N.
2. **Evidence transfer:** TSMOM/AQR is portfolio-level across many assets, equalizing disparate risk; a single-symbol ATR-stop bot already equalizes per-trade risk natively. Crypto: sizing down at capitulation under-sizes the V-recovery; scaling up into the calm-before-a-spike maximizes exposure pre-crash.
3. **Estimator risk:** as realizedVol→0, multiplier→∞, clashing with the 5% cap and creating non-linear interactions during chop.
4. **Offline-validatable:** `decision_outcomes` has pnlPercent/pnlAbsolute/portfolioEquityAtClose; join `trading_decisions` via decisionId for entry/stop/timestamp. Exits frozen ⇒ hypothetical sizing is a linear scalar on realized PnL (bounded by 1%/5%/30% caps).

## Recommendations
**Verdict: redundant double-count / Sharpe-cosmetic.** Native `qty=risk/ATR` already vol-scales; an explicit scaler squares the penalty.
1. Abandon explicit vol-scaling.
2. Remove from backlog (document as "already implemented natively via ATR geometry"). *(Codex/Claude refine this: demote, not strike — current execution is flat-5%-notional, so it's premature/cosmetic with a latent double-count trap, not active redundancy.)*
3. Keep monitoring Loop 25 to cohort end.
4. Then pivot to the adaptive trend-quality / Choppiness entry gate with a rigorous offline OPE check.
