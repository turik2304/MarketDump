# Codex (`--effort xhigh`, 385s) — raw response

> Read-only sandbox; provider could not write its own files. Captured verbatim.

**Finding:** the adaptive trend-quality / Choppiness gate should be demoted from lead to secondary. Plausible, but not yet proven as the highest-leverage next experiment.

Strongest adversarial point — **partly redundant.** The bot already sends multi-timeframe candles and `MarketStructure` to the LLMs (`AnalysisContextBuilder.kt:108-133`), and the prompt explicitly tells providers to judge 4h/1h trend/regime and multi-timeframe alignment (`AiPromptBuilder.kt:46-51`). A code-side ER/Choppiness gate adds deterministic enforcement, not much new raw information.

Funnel is already narrow: provider voting, consensus, avg-confidence gates run before open construction (`DecisionEngineImpl.kt:62-179`); held-position close/reversal runs before the flat-open path (186-234), so a trend gate must be OPEN-only, placed after that branch, before `RiskManager.assess()` (~236-301).

**Unproven claim:** whether ER/Choppiness would have vetoed the 0/8 losers. No local artifact proves it; the ledger records the streak (`ledger.md:420`) but not pre-entry ER/Chop. Those trades may have looked trend-like at entry (the LLMs saw candle structure and all three agreed on many losers) → the gate would pass the same bad trades.

**Data starvation is real.** `effectiveTrust()` returns neutral until `sampleCount ≥ minOutcomesForSelfTeaching` (`DecisionEngineImpl.kt:40-50`; floor 50 in `AppConfig.kt:81-87`). With per-model samples ~25-28, a filter removing 20/40/60% of opens stretches time-to-50 by ~1.25/1.67/2.5×. Acceptable only if replay shows a large paired OEC gain.

**Overfit risk high.** ADX>25 worsened ETH PF 1.41→0.52 (`260608-diversification-and-whipsaw/260608-synthesis.md:11-15`). With 30 outcomes, no parameterized threshold is trustworthy without chronological holdout, suppressed-trade-as-zero scoring, block-bootstrap CI, opportunity-retention checks.

**Ranking:** (1) finish Loop 25 unchanged; (2) **lead next = wire RAG memory C.P1** — genuinely missing info (`KnowledgeRetriever.kt:14-52`, `EmbeddingProvider.kt:6-13` interfaces only; `retrievedExperiences` empty in `AnalysisResult.kt:53-68`); (3) build a decision-replay harness for entry filters + provider calibration (precondition for trusting ER/Choppiness); (4) provider calibration / trust retune (dormant + soft; `SelfCalibrationWorker.kt:274-293`); (5) adaptive ER/Choppiness gate — secondary, offline-first; (6) wait/measure; (7) vol-scaled sizing stays demoted.

**If ER/Choppiness survives:** not a binary live veto first. Offline replay: join `decisions.source_cycle_id` + `analysis_results` + `decision_outcomes`; reconstruct decision-time candles; compute 1–2 pre-registered global metrics; score vetoed trades as zero/missed; require paired Δnet-R 95% block-bootstrap LB>0, PF≥1.2, ≥70% opportunity retention. If shipped: env-gated, paper/DEMO-only, fail-open on missing data, OPEN-only, telemetry for score/components/threshold-band/would-block/outcome.

**VERDICT:** not the lead lever — demote to secondary offline candidate (compresses data the LLMs already see, risks starving the 50-outcome flywheel, overfit-prone at 30 outcomes). Single next experiment after Loop 25: **C.P1 RAG memory in offline/shadow mode** — feed providers their own similar past wins/losses, measure whether directional hit-rate and calibrated abstention improve before changing live gates.
