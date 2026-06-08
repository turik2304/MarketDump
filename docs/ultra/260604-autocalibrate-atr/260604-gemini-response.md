# Gemini (--effort high) — ATR auto-calibration deep research

Based on a deep analysis of `AtrExitPlanner.kt`, `SelfCalibrationWorker.kt`, `ExitRuleBacktestRunner.kt`, and the current configuration constraints in `AppConfig.kt`, here is the decisive, reasoned analysis regarding your exit policy geometry.

### DECISIVE RECOMMENDATION: DO NOT AUTO-CALIBRATE YET
**You are in a non-stationarity trap.** Exits are not just trade outcomes; they are the *measurement instrument* by which you validate your entry edge. Auto-tuning exit parameters on an `N=37` dataset (12 live + 25 OPE) will immediately destroy the comparability of all prior and future data points, creating a feedback loop of statistical noise. 

**Freeze the exit geometry entirely and accumulate.** A high-ROI, zero-data mathematical fix (shifting from a simple moving average to Wilder's RMA for your ATR computation) is the only change justified today.

Here are the concrete positions answering your four questions.

---

### 1. MECHANISM: Math/Statistical Algorithm > AI Engine
**Verdict: LLMs have no place determining numeric exit parameters.**
An LLM deciding that a stop multiplier should be `1.3` instead of `1.25` is hallucinating precision; they are fundamentally probabilistic language models, not numeric optimizers. 

Where an LLM *does* add value is qualitative regime classification (e.g., "we are in a low-volatility chop regime"). However, the precise translation of that regime into geometric thresholds (`exitAtrStopMultiplier`, `exitRewardRiskRatio`) must be governed by a **deterministic, math-based algorithm** optimized against historical `ExitRuleBacktestRunner` objective functions.
*   **Determinism & Auditability:** The current `AtrExitPlanner.kt` is a pure, stateless function. Changing parameters dynamically via AI injects massive lookahead risks and non-deterministic behavior that you cannot reliably backtest.
*   **Latency & Cost:** Triggering an LLM inference to establish exit geometry on every trade adds latency to the critical path and burns token budget for no empirical gain over ATR's inherent volatility-scaling.

**The Hybrid Boundary:** If you must use AI, use the LLM to vote on the *regime* (Trend vs Mean-Reverting) during the entry consensus. Then, use a deterministic lookup table to select a statistically backtested multiplier/RR pair for that specific regime. 

### 2. DYNAMIC vs STATIC: Keep it Globally Static for Now
**Verdict: Keep `exitAtrStopMultiplier` and `exitRewardRiskRatio` as global static values.**
As noted, your `SL` already scales dynamically with the ATR% (i.e., absolute risk expands in high vol). 

Conditioning the *multiplier* on per-symbol or regime buckets is statistically invalid right now. If your total sample size is 37, partitioning that into 4 regime buckets yields ~9 samples per bucket. You cannot mathematically tune a two-parameter surface (`multiplier` × `RR`) on 9 samples without catastrophic overfitting. 

Until your baseline sample size reaches statistical power (see below), introducing per-regime dynamic multipliers introduces degrees of freedom you lack the data to penalize.

### 3. SHOULD WE DO THIS AT ALL RIGHT NOW?
**Verdict: Absolutely not. This is premature optimization.**
*Steelman constraint:* `SelfCalibrationWorker.kt` (lines ~265) rightly enforces a hard trust shrinkage: `sampleFactor = min(1.0, sampleCount / config.minOutcomesForSelfTeaching)`. Currently, `minOutcomesForSelfTeaching` is `50`. 

You are at 12 realized trades. Any exit policy change alters the survival path of a trade. If you reduce the SL multiplier, a trade that previously hit your TP may now hit your SL prematurely. **If you change the exit policy now, you reset your `sampleCount` to 0 because the new outcomes are no longer comparable to the old ones.**

**The Concrete Gate:** Do not attempt any data-driven auto-calibration until you have `sampleCount >= 100` (twice your self-teaching minimum) under a *frozen, static* exit geometry. You must prove the entry signal possesses a raw edge before you try to optimize the exit extraction. 

### 4. THE CONCRETE CALIBRATION DESIGN (If/When the Gate is Crossed)
When `N >= 100` and you are ready to calibrate, **do not invent a new online calibration loop.** Follow this design:

**A. The Objective Function:** 
Optimize for **Average R-Multiple (`avgRMultiple`)** natively computed by `ExitRuleBacktestRunner.kt` (line ~55). Do not optimize for Win Rate (which favors tiny TPs) or raw PnL% (which ignores risk distance). `avgRMultiple` normalizes the return by the risk taken, giving you a true Expectancy metric. Add an L2 regularization penalty against trade count drop-off to prevent the optimizer from selecting a massive SL that only triggers on one lucky out-of-sample outlier.

**B. The Protocol (Walk-Forward OOS):**
Perform an offline Grid Search / Bayesian Optimization over a bounded space: 
*   `multiplier` ∈ `[1.0, 2.5]`
*   `RR` ∈ `[1.0, 3.0]`

Use an expanding window: train on the trailing `calibrationWindowDays=90`, test on an unseen forward 14-day holdout.

**C. The Safety Machinery (Reuse `SelfCalibrationWorker`):**
If the offline algorithm finds a better configuration, it must be subjected to the same clamps used in `SelfCalibrationWorker.kt` (`applyPerRunClamp` / `clampBy`):
*   Do not shift the global multiplier by more than `maxCalibrationAdjustmentPerCycle` (e.g., 0.15) at a time.
*   Require a **Propose-vs-Auto-Apply** mechanism: The daily worker runs the `ExitRuleBacktestRunner` internally and writes a *ProposedExitConfig* record. A human reviews the offline R-Multiple improvement. If the effect size (difference in means / pooled standard deviation) shows a 95% confidence interval improvement > 0, a human flips the flag.

**D. The Immediate High-ROI Math Fix (Do this today):**
Instead of tuning the multiplier on bad data, **fix the math.**
Look at `strategy/src/main/kotlin/com/marketdump/strategy/AtrExitPlanner.kt` (lines ~94-100). You are using a simple arithmetic mean:
```kotlin
val atr = window.average()
```
A simple moving average (SMA) on true range introduces massive lag; a high-volatility spike 13 candles ago affects the ATR equally as the candle from 1 hour ago. 

J. Welles Wilder designed the ATR using a **Running Moving Average (RMA)** (an exponential smoothing where alpha = 1/period). A simple mean inherently missizes your stops during sudden regime shifts because it weights stale data too heavily.

**Action:** Replace `window.average()` with standard RMA computation. It requires zero data, zero calibration, and mathematically improves the reactivity of your stop-loss sizing to current live edge volatility.
