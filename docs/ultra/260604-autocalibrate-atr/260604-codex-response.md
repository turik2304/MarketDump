# Codex (--effort high) — ATR auto-calibration deep research

**Decisive Recommendation**

Do not auto-calibrate ATR exits now. Keep the current paper-live ATR config frozen, keep collecting trustworthy outcomes, and build a deterministic offline/forward candidate scorer. The premise to challenge is “AI should tune ATR.” It should not. ATR exit tuning is a numerical control problem with a tiny sample, not a language problem.

**1. Mechanism Verdict**

Use math, not an LLM, for parameter choice.

The production planner is already deterministic and pure: `AtrExitPlanner` computes ATR%, clamps stop distance, and derives TP from fixed R:R at [AtrExitPlanner.kt:40-75](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/AtrExitPlanner.kt:40), with simple-mean ATR at [AtrExitPlanner.kt:95-112](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/AtrExitPlanner.kt:95). The backtest reuses that same planner, not a copy, at [ExitRuleBacktestRunner.kt:32-36](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:32) and [ExitRuleBacktestRunner.kt:356-362](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:356). That is exactly the right architecture.

An LLM adds no reliable edge to “1.25 ATR stop vs 1.5 ATR stop.” It adds nondeterminism, latency, cost, audit friction, and narrative overfit. Its only acceptable role is outside the trading path: summarize reports, propose hypotheses for the deterministic search grid, and flag anomalies for human review. It must not select per-decision exits.

**2. Dynamic vs Static**

Keep one global static parameter set for now.

The stop is already dynamic because SL distance scales with ATR% at [AtrExitPlanner.kt:53-57](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/AtrExitPlanner.kt:53). Adding regime, symbol, or confidence conditioning multiplies degrees of freedom before the system has enough observations.

Per-confidence exits are especially suspect. Confidence is evidence about entry direction, not about the optimal stop geometry. Use confidence for entry gating or sizing, not exit distance, unless a later paired evaluation proves otherwise.

With 12 realized outcomes, conditioning is statistically unserious. Even a simple 3-regime split gives about 4 outcomes per bucket. For dynamic exits, require at least 50 closed outcomes per bucket, not 50 total. Until then, segment reports by symbol/regime for diagnostics only.

**3. Should We Do This Now?**

No live behavior change now. Freeze exits.

Steelman for freezing: the current system finally has ATR exits live and outcome capture stabilizing. Changing exits now changes the measurement instrument, making prior and future outcomes non-comparable. The apparent 9 TP / 3 SL, +619 USDT paper result is encouraging, but with n=12 the uncertainty is enormous. This is exactly where premature optimization creates false confidence.

Concrete gate before any data-driven live exit change:

- At least 50 real closed outcomes under the unchanged incumbent ATR config, matching the self-teaching floor in [AppConfig.kt:70-75](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt:70).
- At least 200 signal-conditioned backtest entries, not grid, with at least 50 per major traded symbol and at least 60 calendar days covered.
- Candidate beats incumbent on paired out-of-sample evaluation with 95% block-bootstrap lower bound of delta mean net R greater than 0, preferably at least +0.05 R/trade.
- Candidate also clears absolute floors: avg-R > 0 and PF >= 1.2, mirroring the current enable gate at [ExitRuleBacktestRunner.kt:143-157](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:143).

Auto-apply should wait longer: at least 150 closed outcomes under stable plumbing, plus repeated proposal agreement across multiple calibration windows.

**4. If/When We Calibrate**

Use a deterministic proposal pipeline, not an online optimizer.

Objective: optimize paired out-of-sample lower-confidence-bound of mean net R multiple versus incumbent, using the same net PnL accounting already in [ExitRuleBacktestRunner.kt:402-415](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:402). Keep unresolved mark-to-window-end behavior from [ExitRuleBacktestRunner.kt:428-442](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:428). Report PF, expectancy, MAE, unresolved rate, and both-touch sensitivity, but do not optimize a single fragile metric.

Initial search space should be deliberately small:

- `exitAtrInterval`: `5`, `60`, `240`
- `exitAtrPeriod`: `10`, `14`, `21`, `28`
- `exitAtrStopMultiplier`: `1.0`, `1.25`, `1.5`, `1.75`, `2.0`
- `exitRewardRiskRatio`: `1.2`, `1.4`, `1.6`, `1.8`, `2.0`
- Keep min/max stop clamps unchanged initially.

Protocol: rolling walk-forward, time-ordered only. Train on prior windows, validate on the next unseen window. No shuffled folds. Bootstrap by day or decision cluster, not individual candles, to avoid overstating confidence.

Implementation path:

1. Extend [ExitRuleBacktestRunner.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:161) from “evaluate current AppConfig” into a sweep/proposal mode that runs `config.copy(...)` candidates.
2. Treat grid fallback as mechanics-only. Its own comments warn that grid entries do not measure signal quality at [ExitRuleBacktestRunner.kt:38-41](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:38) and [ExitRuleBacktestRunner.kt:132-134](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:132).
3. Do not use current `NonActionScoringWorker` as an alternate-config evaluator without refactoring. It scores current production policy and skips primary ATR unavailable cases at [NonActionScoringWorker.kt:188-203](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/NonActionScoringWorker.kt:188).
4. If adding ATR auto-calibration later, reuse the `SelfCalibrationWorker` safety pattern: sample shrinkage at [SelfCalibrationWorker.kt:289-290](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/SelfCalibrationWorker.kt:289), per-cycle clamp at [SelfCalibrationWorker.kt:281-287](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/SelfCalibrationWorker.kt:281), drift clamp at [SelfCalibrationWorker.kt:225-235](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/SelfCalibrationWorker.kt:225), and persisted audit snapshots at [SelfCalibrationWorker.kt:196-266](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/SelfCalibrationWorker.kt:196).

On ATR math itself: evaluate Wilder RMA before exotic estimators. RMA is a higher-ROI candidate than regime-conditioned multipliers because it changes the volatility estimator with only one extra discrete choice and is standard for ATR. Yang-Zhang is less compelling for 24/7 crypto perps; it is more complexity and another overfit path. Start with simple mean vs Wilder RMA as a deterministic offline candidate, not a live change.

Bottom line: freeze AS IS, build the deterministic sweep and proposal reports, require signal-conditioned out-of-sample proof, then human-confirm one global parameter change. No LLM-selected exits and no dynamic regimes until the sample size can actually support them.
