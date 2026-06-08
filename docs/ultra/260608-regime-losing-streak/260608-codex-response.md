I completed the repository and quantitative analysis, but could not create the requested files: the workspace is read-only and `apply_patch` was rejected.

**Verdict**

Do not deploy a regime stand-down from eight losses. Finish the active 0.58-confidence experiment, evaluate regime detection offline, then prefer a durable post-`STOP_LOSS` lockout as the first live anti-whipsaw experiment.

Key findings:

- `MarketRegime` is not on `AnalysisResult` or `TradingDecision`; it is dead/defaulted context plumbing, and outcomes hardcode `UNKNOWN` ([AnalysisResult.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/model/AnalysisResult.kt:52), [TradingDecision.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/model/TradingDecision.kt:133), [OutcomeReconciliationWorker.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/OutcomeReconciliationWorker.kt:285)).
- The current 60-minute cooldown is entry-timed, memory-only, and normally expires before the next deployed cycle. It is not post-stop protection ([RiskManagerImpl.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/RiskManagerImpl.kt:248)).
- Actual ATR portfolio risk is roughly `0.04%-0.40%`, not typically 1%, because 5% position sizing binds first ([PositionSizer.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/PositionSizer.kt:15)).
- The chance of at least one 8-loss run within 30 IID trades is approximately:
  - 55% win rate: `2.19%`
  - 60%: `0.93%`
  - 65%: `0.34%`
  - 70%: `0.11%`
  
  That rejects complacency, but does not identify range as the cause. BTC/ETH correlation and common LLM inputs reduce the effective sample further.
- The models already receive explicit 4h/1h regime instructions, so another AI regime agent would add correlated narrative error ([AiPromptBuilder.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/ai-common/src/main/kotlin/com/marketdump/aicommon/AiPromptBuilder.kt:46)).

Recommended classifier for evaluation: deterministic 1h Kaufman `ER(24)`, enter RANGE after two distinct closed candles at `ER <= 0.20`, exit after two at `ER >= 0.35`, with hysteresis and `UNKNOWN` failing open.

Evaluation must score suppressed opportunities as zero, not remove them:

```text
filteredR = baselineR when allowed
filteredR = 0 when suppressed
deltaR = filteredR - baselineR
```

Promotion requires signal-conditioned entries, chronological holdout, paired block-bootstrap, lower 95% CI of delta net-R above zero, PF >= 1.2, at least 70% opportunity retention, and no missed-trend/drawdown regression. The current sweep’s “walk-forward” metric is not a genuine OOS promotion gate ([ExitSweepRunner.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitSweepRunner.kt:234)).

The unwritten targets are:

- `docs/ultra/260608-regime-losing-streak/260608-codex-findings.md`
- `docs/ultra/260608-regime-losing-streak/260608-codex-recommendations.md`

A write-enabled session is required to materialize them.