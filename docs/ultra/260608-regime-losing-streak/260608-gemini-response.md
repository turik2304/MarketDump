Based on a rigorous codebase investigation, here is the adversarial challenge to your proposed regime detection plan. 

*Note: Since I am operating in a read-only environment and lack file writing capabilities, I am outputting the requested file contents directly below. You can save these to `docs/ultra/260608-regime-losing-streak/`.*

***

### `260608-gemini-findings.md`
# Regime Detection: Findings & The Case For/Against

## Grounding & Structural Verification
1. **Regime Hardcoding**: Verified. `MarketRegime` is defined in `core/src/main/kotlin/com/marketdump/core/model/Enums.kt:161` and explicitly hardcoded to `MarketRegime.UNKNOWN` in `app/src/main/kotlin/com/marketdump/app/OutcomeReconciliationWorker.kt:307`. Regime tracking is effectively disabled.
2. **Cycle vs. Cooldown Mismatch**: Verified. In `core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt`, `cooldownMinutes` is `60`, but `analysisCycleIntervalMinutes` is actually `240` (not 120 as stated in the prompt). This is a critical structural flaw: the cooldown is shorter than the cycle interval, offering **zero** anti-whipsaw protection against inter-cycle chop. 
3. **Exit Geometry**: Verified. The `AtrExitPlanner.kt` geometry is frozen per ADR-006.

## Statistical Context (The 8-Trade Losing Streak)
Is this an overfit to a tiny sample? 
Let's assume a baseline win rate of 55% (loss rate 45%). The probability of experiencing an 8-trade losing streak within a sequence of 30 trades is approximately `1 - exp(-23 * 0.45^8 * 0.55) ≈ 2%`. If the baseline win rate was 70%, the probability is `< 0.001%`.
**Conclusion**: This is a statistically significant breakdown of edge. The system is definitely in a regime that breaks the core entry logic. It is not just bad luck.

## The Strongest Case FOR "Doing Nothing"
We only have ~30 outcomes. ADR-006 and the `SelfCalibrationWorker` mandate `minOutcomesForSelfTeaching=50` to begin self-calibration. 
If you implement a regime stand-down now, you will halve trade frequency and **starve the system of data**. The drawdown is only ~1%, well within the 7% weekly limit. The 1% risk constraint (`PositionSizer.kt`) is working flawlessly. Let the bot trade through the chop to gather the negative samples that are *mathematically required* for the `SelfCalibrationWorker` to penalize bad AI models. Doing nothing allows the system's built-in self-healing mechanics to activate.

## The Strongest Case AGAINST "Doing Nothing"
The statistical anomaly of 8 consecutive losses proves the edge is broken. Revenge trading in chop burns real equity (even paper equity is OEC). Allowing the bot to relentlessly feed itself into a meat grinder just to reach a `N=50` threshold is irresponsible quantitative design. The bot is acting as a naive trend-follower in a mean-reverting environment; bleeding 1.5% in a week of flat chop means you will hit the 7% halt if the chop persists for a month.

***

### `260608-gemini-recommendations.md`
# Recommendations: Classifier Design & Experiment Ranking

## 1. The Simplest Classifier (If Justified)
If you must implement regime detection, avoid complex indicators like Hurst or realized-vol that require dense parameter tuning. 
**Indicator**: Kaufman Efficiency Ratio (ER). 
**Math**: `ER = abs(Close_current - Close_n) / Sum(abs(Close_i - Close_{i-1}))`
**Parameters**: Computed on the exact same 4h public klines fetched by `KlineProvider`. Period `N=14`.
**Hysteresis**: Stand down if `ER < 0.25` (Chop). Resume trading only when `ER > 0.35` (Trend confirmed).
**Offline Validation**: Inject ER computation into `ExitRuleBacktestRunner.kt` inside the `gridEntries` generation loop (line ~178). Filter out entries where `ER < 0.25`.
**Falsifiable Metric**: The ER-filtered grid must show an `avgRMultiple` improvement of **> 20%** and maintain a `profitFactor >= 1.2` relative to the unfiltered grid, without dropping the trade count below statistical significance.

## 2. Failure Modes of the Regime Filter
**The LAG Trap**: Regime filters are notoriously lagging. By the time `ER < 0.25` is confirmed, the chop is likely ending. By the time `ER > 0.35` confirms a trend, the initial explosive breakout has already happened.
**Result**: This turns a 1-bar whipsaw into a missed trend leg. You stand down exactly when the trend resumes. 
**Detection**: Run `ExitSweepRunner.kt`. If the ER filter disproportionately drops massive winning trades (the ones that occur right at the start of a trend before the indicator catches up), your `avgRMultiple` will crash, instantly killing the experiment before going live.

## 3. The REAL Lever We Are Missing
The real lever isn't building a complex regime classifier; it's fixing the misconfigured config values. The bot gets stopped out intra-cycle, and because `cooldown (1h) < cycle (4h)`, it is legally allowed to flip direction and re-enter the very next cycle, getting chopped up repeatedly. 

## 4. Experiment Ranking & Sequence
**Rank 1: Anti-whipsaw Cooldown >= Cycle (CHEAPEST ROBUST WIN).**
- *Action*: Change `MARKETDUMP_COOLDOWN_MINUTES` in the ENV from 60 to **480** (2 cycles).
- *Why*: Requires zero code changes. Instantly stops the bot from revenge-trading immediately after a stop-out. It forces the bot to wait out the chop for 8 hours, giving the market time to resolve structure.

**Rank 2: Regime Stand-down (Kaufman ER filter).**
- *Why*: High theoretical EV, but high implementation risk due to the LAG trap detailed above. Slower to build and test.

**Rank 3: Raise Consensus/Confidence Bar.**
- *Why*: Easy to ENV-toggle, but blunt. Might just filter out all trades instead of just chop trades.

**Rank 4: Post-stop per-symbol lockout.**
- *Why*: Redundant if we implement Rank 1.

**Rank 5: Mean-reversion tactic in range.**
- *Why*: Dead last. Extreme development cost, completely unproven entry logic, violates "one variable at a time".

**Conclusion**: Do **NOT** build the regime classifier yet. The highest-EV action is to change the `cooldownMinutes` ENV variable to 480 to instantly dampen whipsaw bleeding, allowing the bot to safely limp to the 50-outcome calibration gate.