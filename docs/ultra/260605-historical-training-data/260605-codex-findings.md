# Codex Deep-Research Findings

> Provided inline by Codex (llm-proxy) — it could not write files (read-only sandbox), so Claude saved its output here verbatim. 4 subagents + local verification; ~552s; input 2.76M tok.

## Core Findings
The idea is useful, but "train our engine" is the wrong framing for this repo. MarketDump's engine is LLM-consensus, not a gradient-trained model: providers are inference-only via `AiAnalysisProvider.kt:11`, the cycle calls providers then evaluates consensus in `AnalysisCycleWorker.kt:213`, and the 2/3 consensus plus 0.6 confidence gate lives in `DecisionEngineImpl.kt:62` with defaults in `AppConfig.kt:28`.

The best first move is historical **evaluation/calibration**, not fine-tuning. The repo already has the right primitives: eval-only Bybit kline backtesting in `ExitRuleBacktestRunner.kt:21`, counterfactual NoAction scoring in `NonActionScoringWorker.kt:33`, and self-calibration safety machinery in `SelfCalibrationWorker.kt:55`.

**Data correction:** ETH 2010 data does not exist. Ethereum launched July 30, 2015 per ethereum.org; Kraken announced ETH trading August 8, 2015. BTC has on-chain history from 2009 and exchange pricing from 2010, but early BTC spot history is thin and not comparable to modern Bybit perpetuals. Santiment itself says Bitcoin price data starts July 2010 because there were no exchanges/markets before then.
Sources: ethereum.org/ethereum-history, blog.kraken.com (ETH trading), academy.santiment.net/sanapi/fetching-metrics.

**Bybit** is the most venue-faithful source for this bot, but it cannot provide 2010 history. Use symbol `launchTime`, kline page limit 1000, funding/OI page limit 200, and listing-date filters.
Sources: bybit v5 docs — market/kline, history-fund-rate, open-interest, instrument.

## Recommendation
Start this week by adding an eval-only `gateBacktest`/`historicalGateEval` CLI patterned after `exitBacktest`: public Bybit klines only, no `TradeExecutor`, no private keys, no live behavior changes. Use it to report taken-trade outcomes, rejected NoAction counterfactuals, confidence bands around 0.6, consensus-ratio bands around 2/3, per-symbol results, and walk-forward validation.

**Do NOT** fine-tune first. **Do NOT** label every candle BUY/SELL from future returns. **Do NOT** inject hand-picked BTC 2010 examples into the prompt before you have replay metrics.

**Critical leakage warning:** A full replay also needs an `asOf`-safe context builder, because current `AnalysisContextBuilder.kt:80` fetches latest/current data and would leak future data in historical replay.
