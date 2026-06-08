# Concrete Recommendations

> Provided inline by Gemini (llm-proxy), saved verbatim by Claude.

## What NOT to do
*   **ABORT any effort to source 2010–2017 data.** The microstructure is irrelevant to modern perp trading, ETH did not exist for half of it, Bybit did not exist, and high-tier Santiment data for that depth costs $1,600+/month.
*   **ABORT full LLM replay backtesting.** Replaying years of historical bars through Gemini/Claude/OpenAI concurrently will result in massive API bills and rate-limit throttling without guaranteeing out-of-sample success.

## The Highest-Leverage Path Forward
Instead of forcing classical ML training onto an LLM architecture, play to the architecture's strengths. Focus exclusively on the **2021–2024 Bybit Perpetual Era**.

**Phase 1: Zero-LLM-Cost Offline Calibration (1 Week Effort)**
1.  Extend the pattern already established in `ExitSweepRunner.kt`.
2.  Gather a fixed dataset of Bybit public klines and Santiment metrics from 2021-2024.
3.  Build a sweep runner to statistically backtest and optimize the `AppConfig` variables: `minAverageConfidence` (the 0.6 gate) and `minConsensusRatio`, bypassing the LLM entirely by evaluating historical indicator setups against forward returns.

**Phase 2: Un-Stub the RAG Memory Subsystem (High Impact)**
1.  As noted in `docs/ops/loop/context.md` (§6), the RAG memory subsystem is the "biggest signal-quality lever".
2.  Use the 2021-2024 dataset to build a vector database of historical `MarketSnapshot` structures paired with their true 24h forward-returns (the labels).
3.  Modify `AiPromptBuilder.kt` so that when a new live state arrives, the RAG system fetches the 3 most similar historical setups and injects them into the `SYSTEM_PROMPT` as few-shot exemplars (e.g., *"Here are 3 times in history the market looked exactly like this, and here is what happened next..."*). This natively trains the LLM consensus engine using context rather than gradient descent.
