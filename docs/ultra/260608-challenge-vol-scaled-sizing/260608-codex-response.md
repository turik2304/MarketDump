# Codex (`--effort xhigh`, 738s) — raw response

> Provider ran read-only (could not write its own files); captured verbatim.

I used the subagents and folded their code/offline/runtime/evidence/sequencing reviews into this. File write failed: `apply_patch` was rejected by the read-only sandbox. No tests were run; analysis only.

## Findings
Core finding: the proposal is **premature and mostly risk-shaping**, not proven edge. Current code has latent inverse-stop sizing in `PositionSizer.kt:20-30`:
```kotlin
maxRiskUsd = portfolioUsd * risk%
positionQty = maxRiskUsd / abs(entry - stop)
positionValueUsd = positionQty * entry
cappedValueUsd = min(positionValueUsd, maxPositionSize)
```
ATR stop distance computed in `AtrExitPlanner.kt:60-64`. So structurally yes: fixed-fractional risk + ATR stop ⇒ latent `size ∝ 1/ATR`.

But under current defaults it usually does **not** execute that way. Max position 5%, risk cap 1%, ATR stop clamp 0.8%–8.0% (`AppConfig.kt:28-39, 53-63`). `DecisionEngineImpl` requests 5% (`:287-295`); `RiskManagerImpl` takes `min(requested, recommended, max)` (`:82-95`). Quantitatively: `recommendedSizePct = 1/stopPct*100`, so even an 8% ATR stop recommends 12.5% notional, then caps to 5%. Actual at-stop risk ≈ `5% * stopPct` = 0.04%–0.40% equity across the ATR clamp. So this is **not literal executed vol-squared sizing today**. It becomes double-counted if you later loosen caps or apply realized-vol scaling to a binding risk-sized notional: `1/ATR stop * 1/realized vol`.

OEC impact: with unchanged entries/exits, sizing changes dollar PnL distribution, not win rate, exit reason, trade return %, or expectancy on notional. Reweight ≈ `newPnl = oldPnl * newSizePct/oldSizePct`. Since OEC is risk-adjusted and the sample is only 30 outcomes (`current.md:3-6,19-20`), a scaler only helps if high realized vol predicts worse next-trade R for this bot. Otherwise it's Sharpe/calmness cosmetic and may reduce positive-dollar expectancy.

Evidence transfer: MOP/TSMOM, AQR, Moreira-Muir is real but portfolio-level, multi-asset, long-horizon, target-vol oriented — not a direct proof for one crypto paper bot.
- TimeSeriesMomentum (Moskowitz/Ooi/Pedersen), AQR Century of Evidence, Moreira-Muir NBER w22208, Cederburg et al. critique, Borgards crypto TSMOM.

## Code analysis
- Exit geometry selected `DecisionEngineImpl.kt:244-285`.
- Risk sizing/clamp `RiskManagerImpl.kt:82-107`.
- Executed order notional uses **available balance, not total equity** `BybitTradeExecutorImpl.kt:196-200`.
- Qty floored/validated `InstrumentRegistry.kt:48-75`.
- Offline replay tractable: outcomes have decisionId/PnL/closeTime/equity-at-close (`DecisionOutcome.kt:16-38`); decisions have symbol/side/timestamp/entry/stop/target/size (`TradingDecision.kt:28-64`); outcome pnl% is closed PnL over actual notional (`OutcomeReconciliationWorker.kt:272-305`); public klines bounded by timestamp (`KlineProvider.kt:41-48`).
- Caveats: no exact equity-at-open, actual open fill, executed qty, available balance at open, funding, min-notional, or exact cap-path replay. Sharpe/Sortino/equity drawdown explicitly not computable today (`kpis.sql:74-75`).

## Recommendations
Do not ship during Loop 25 (already enabled/measuring `current.md:3-6`; one-variable + pre-check protocol `context.md:36-56`, `README.md:15-29`). Do not touch exits; ADR-006 freezes them (`006-adaptive-exit-tuning.md:49-65`).

If it survives offline replay, use a **downscale-only throttle**, not pure inverse-vol:
```
baseSizePct = min(requested, riskSized, maxPosition)
multiplier  = clamp(targetVol / realizedVol, 0.50, 1.00)
finalSizePct = baseSizePct * multiplier
```
Use confirmed 1h close-to-close realized vol over a **pre-registered global window**, no per-symbol tuning, no scale-up, no guardrail loosening, default off, PAPER+DEMO-only ENV validation, and telemetry for base size, final size, multiplier, realized vol, target vol, stop distance, risk %, and fallback reason.

**Verdict:** for this bot, volatility-scaled sizing is **premature and mostly Sharpe/risk cosmetic**, with a real future double-count risk if combined with binding ATR fixed-fractional sizing. Next step: offline reweighting replay over existing outcomes + public klines **after** Loop 25; if it doesn't show paired OEC improvement, the better lever is entry restraint / trend-quality gating, not another sizing layer.
