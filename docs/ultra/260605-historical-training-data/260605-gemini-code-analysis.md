# Architecture Fit: LLM Consensus & "Training"

> Provided inline by Gemini (llm-proxy), saved verbatim by Claude.

The `MarketDump` engine does **NOT** use traditional gradient-descent ML models. It is a trust-weighted LLM-consensus engine. Therefore, "learning on historical data" must be mapped to specific architectural concepts in this codebase.

## Codebase Implementation Details
*   **LLM Consensus Engine:** (`strategy/src/main/kotlin/com/marketdump/strategy/DecisionEngineImpl.kt`) Collects asynchronous `AnalysisResult`s from AI providers, applying a `minConsensusRatio` (default 2/3) and a `minAverageConfidence` gate (the "NoAction 0.6 gate" defined in `AppConfig.kt`).
*   **Current "Training" (Self-Calibration):** (`app/src/main/kotlin/com/marketdump/app/SelfCalibrationWorker.kt`) The engine "learns" organically. It runs daily at UTC midnight, reconciling real `DecisionOutcome`s and updating `ModelPerformanceSnapshot.effectiveTrust` to weight the best-performing LLMs higher over time.
*   **Prompt Architecture:** (`ai-common/src/main/kotlin/com/marketdump/aicommon/AiPromptBuilder.kt`) Builds a canonical JSON/CSV prompt ensuring all providers see identical, lookahead-free `AnalysisContext` states.
*   **Offline Param Sweeps:** (`app/src/main/kotlin/com/marketdump/app/backtest/ExitSweepRunner.kt` & `sweep/ExitRuleSweepMain.kt`) A dedicated evaluation harness exists for offline mathematical parameter sweeps (like ATR multipliers).

## What "Training" Means in This Architecture
1.  **Market Replay Backtesting:** Piping 10 years of 4H historical data through the live `DecisionEngineImpl` would require hundreds of thousands of LLM API calls. This is cost-prohibitive and slow.
2.  **Offline Threshold Calibration:** Running historical states against a local statistical optimizer to purely tune the `minAverageConfidence` gate (similar to what `ExitSweepRunner` does for exits).
3.  **RAG / Few-Shot Exemplars:** The `docs/ops/loop/context.md` file notes that the Memory subsystem (RAG) is currently **STUBBED**. This is the native way an LLM "learns" from history: finding past market analogues and injecting them into the prompt.
4.  **Supervised Feature Extraction:** Training a separate, classical ML model (e.g., XGBoost) on Santiment/Bybit history, and feeding its discrete output (e.g., "Regime: Bearish, 80% confidence") into `AiPromptBuilder` as a new market data field for the LLMs to read.
