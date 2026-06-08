**Verdict**

Fast intraday chop is not realistically tradable by MarketDump’s 120-minute LLM loop. The only credible offensive hypothesis is a separate, deterministic slow range-fade strategy. Until it proves positive OOS expectancy, stand down in confirmed chop.

Key findings:

- Custom SL/TP is already supported by [TradingDecision.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/model/TradingDecision.kt:28) and submitted atomically by [BybitTradeExecutorImpl.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/bybit/src/main/kotlin/com/marketdump/bybit/BybitTradeExecutorImpl.kt:221).
- The hardwiring is [DecisionEngineImpl.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/DecisionEngineImpl.kt:244): every flat-symbol trade gets the ATR trend exit.
- `MEAN_REVERSION` exists in the prompt, but consensus ignores tactic identity and votes only on direction: [ProviderVoteResolver.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/ProviderVoteResolver.kt:21).
- Small fades face approximately 15 bps round-trip costs. A 0.3% TP/SL requires roughly a 75% win rate after costs.
- The current grid evaluator cannot validate range trading because it permits overlapping independent entries and lacks range-conditioned triggers: [ExitRuleBacktestRunner.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/app/src/main/kotlin/com/marketdump/app/backtest/ExitRuleBacktestRunner.kt:271).
- ADR-006’s freeze and evidence gate still apply; calling this a second strategy is not an exemption: [006-adaptive-exit-tuning.md](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/docs/adr/006-adaptive-exit-tuning.md:49).

Recommended research candidate:

- 1h Kaufman `ER(24)`.
- RANGE after two closed candles with `ER <= 0.20`; exit after two with `ER >= 0.35`.
- Fade penetration and close back inside a prior 24-candle boundary.
- Fill on the next 1m open.
- Frozen midpoint target; stop `0.25 * ATR(14)` beyond the boundary.
- Maximum 12-hour hold.
- Chronological one-position-per-symbol evaluator with 1m paths.
- Kill if profitability disappears under +20 bps entry degradation or doubled costs.

The requested reports were fully drafted, but the workspace is mounted read-only. The patch creating these files was rejected:

- `docs/ultra/260608-trade-effectively-in-whipsaw/260608-codex-findings.md`
- `docs/ultra/260608-trade-effectively-in-whipsaw/260608-codex-recommendations.md`

Workspace write access is required to persist them.