# Claude's Independent Research (3 subagents: data-digger + Explore + web fact-check)

## A. Engine architecture (data-digger)
- **LLM-consensus, not trainable.** `DecisionEngineImpl.evaluate()` (`strategy/.../DecisionEngineImpl.kt:54-376`) takes already-computed `AnalysisResult`s from 3 providers (Gemini/Anthropic/OpenAI), forms a **trust-weighted** vote, then gates. Trust weights (`model_performance.trust_weight`) are the only existing "learning," updated daily by `SelfCalibrationWorker`.
- **The "0.6 gate"** = `AppConfig.minAverageConfidence` (default 0.6, `AppConfig.kt:33`), applied at `DecisionEngineImpl.kt:171`. The 2/3 consensus gate = `minConsensusRatio` (`AppConfig.kt:32`), applied at `:151`. Both env-overridable, neither auto-tuned.
- **A real backtest/eval stack already EXISTS:** `ExitRuleBacktestRunner` (lookahead-free kline backtest, `:exitBacktest`), `ExitSweepRunner` (600-candidate grid, walk-forward OOS, block-bootstrap CI, `:exitSweep`), `OutcomeReconciliationWorker` (writes `decision_outcomes` from live closed PnL), `NonActionScoringWorker` (OPE-lite counterfactual PnL for rejected trades → `non_actions.hypothetical_outcome_percent`).
- **Embeddings infra is a STUB:** `EmbeddingProvider` interface + `EmbeddingsTable` (pgvector) exist but nothing is wired. This is the anchor for RAG.
- **Cleanest integration points:** (1) add `historicalExemplars` to `AnalysisContext` → render in `AiPromptBuilder.build()`; (2) a new `AiAnalysisProvider` impl backed by a local ML model auto-joins consensus + gets trust-weighted; (3) the `non_actions` table is **already a labeled dataset** for gate calibration — no new data needed.

## B. Data pipeline (Explore)
- `market_events` table (`storage/.../MarketEventsTable.kt`): JSONB payload, types = PRICE_UPDATE, CANDLE_UPDATE, DERIVATIVE_METRIC (funding/OI), LIQUIDATION_EVENT, ON_CHAIN_METRIC, SOCIAL_METRIC, NEWS_SIGNAL. No TTL → persists forever. Indexed by (symbol, type, timestamp).
- **Santiment is ALREADY fully integrated** (`santiment/` module: `SantimentCollectorImpl`, `MetricRegistry` with 30+ metrics across on-chain/social/dev/derivative, `CompositeSignalDetector` with 6 signal types, signal calibration). It polls **live forward** at hourly/4h/daily cadences with quota management (80k/mo Sanbase Max).
- Bybit: WS for live tickers/klines(1h,4h)/liquidations; REST `/v5/market/kline` (≤200/call) for on-demand multi-TF history (1m/5m/1h/4h fetched per analysis cycle).
- **No historical backfill exists.** Data is forward-only live. Building a historical corpus = a new job fetching Bybit REST + Santiment GraphQL ranges and writing `market_events`. DB retains indefinitely.

## C. External fact-check (web)
- **ETH did NOT exist in 2010.** Genesis July 30, 2015; first exchange trade Aug 7–8, 2015 (Kraken, ~$2.77). 2014 = ICO price point only, not a market.
- **BTC:** on-chain from genesis Jan 3, 2009; first exchange trade Mt. Gox Jul 17, 2010 ($0.04951). Thin/gappy/single-venue (Mt. Gox) until ~2013.
- **Santiment:** GraphQL/SanAPI. Depth is **non-uniform** — price deep, but Twitter sentiment ≈ Feb 2018, Telegram ≈ Mar 2016, dev-activity ≈ 2017. Plan caps: **Free/Pro = 1yr history + 30-day lag on restricted metrics**; **Max $249/mo = 2yr, no lag**; full history = Business/Enterprise (custom, not public). **No point-in-time guarantee** — metrics are versioned/recomputed, latest interval is preliminary (`includeIncompleteData=false`) → real look-ahead risk.
- **Bybit:** founded Mar 2018, launched Dec 2018, BTC inverse perp early 2019, USDT perps 2020. Realistically retrievable deep REST history ≈ 2020–2021; verify earliest timestamp per symbol empirically. Per-symbol listing dates + delisting survivorship matter.

### Cross-provider discrepancy to verify live
Santiment **Max** plan history depth: this research said **2 years** (per academy.santiment.net pricing page); Gemini said **5 years**. Both agree full deep history needs Business+ ($1,600+/mo). Verify on the live pricing page before any purchase (pricing/limits change).
