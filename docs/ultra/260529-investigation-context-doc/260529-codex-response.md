I completed the deep research pass with four subagents covering storage/KPIs, consensus gates, collectors/runbook, and execution/risk.

I could not write the requested files because the workspace is effectively read-only for file edits: `apply_patch` was rejected with `writing is blocked by read-only sandbox`, and `docs/ultra/260529-investigation-context-doc` is not writable. The directory exists, but the markdown files were not created.

Key conclusions:

- Best long-term doc format: small set, not one bloated file:
  - `context.md` stable system model/runbook/KPI catalog/invariants
  - `current.md` volatile per-loop snapshot
  - `ledger.md` append-only experiment ledger
  - `sql/*.sql` reusable extraction queries
- Current primary blocker is confirmed in code: consensus and confidence gates stop trading, especially `minAverageConfidence=0.6` and `minConsensusRatio=2/3` in [AppConfig.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt:27), enforced in [DecisionEngineImpl.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/strategy/src/main/kotlin/com/marketdump/strategy/DecisionEngineImpl.kt:101).
- The universe is only BTC/ETH in [StaticTradingUniverse.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/config/StaticTradingUniverse.kt:13), and cycles run every 240 minutes by default in [AppConfig.kt](/Users/artursibagatullin/AndroidStudioProjects/MarketDump/core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt:47).
- KPIs are mostly computable from `decisions`, `decision_outcomes`, `analysis_results`, and `ai_call_audits`, but true fees, slippage, order/fill quality, and precise order attribution are not yet reliable because those fields are not populated or persisted as first-class execution records.
- First loops should prioritize safely starting demo trades: expose env knobs for gates/risk/cadence, lower paper confidence threshold to around `0.55`, shorten demo cadence to around 60 minutes, persist more non-action reasons, and fix execution observability before live trading.

The exact target files I attempted to create were:

- `docs/ultra/260529-investigation-context-doc/260529-codex-findings.md`
- `docs/ultra/260529-investigation-context-doc/260529-codex-context-doc-template.md`

I also corrected one SQL detail while synthesizing: payload JSONB columns often store serialized JSON strings, so KPI SQL should parse payload fields with `(payload #>> '{}')::jsonb` before extracting nested keys like `pnlAbsolute`.
