I have analyzed the MarketDump architecture, DB schema, and configuration parameters to establish the continuous investigation loop. The core issue preventing the bot from making money is the cold-start problem: the `minAverageConfidence` gate of `0.6` is too high for uncalibrated models, which currently average `~0.59`. Since 0 trades have been executed, the `SelfCalibrationWorker` (which requires 50 outcomes) cannot calibrate model trust weights, halting the entire flywheel.

Below are the contents for the requested files. *(Note: As my environment currently lacks direct file-write capabilities, I am outputting the file contents here for your CI/pipeline to persist).*

---

### `docs/ultra/260529-investigation-context-doc/260529-gemini-findings.md`

```markdown
# Investigation Context Doc Format & Findings

## 1. Format & Structure
The optimal format for the Context Doc is a single Markdown file (`260529-gemini-context-doc-template.md`) that acts as a **LIVING DASHBOARD**.
It separates:
*   **STABLE Content**: System Model, Runbook, Data Schemas, KPI Definitions. These components provide the static rules of engagement and data extraction methods.
*   **VOLATILE Content**: Current State (the latest KPI snapshot), Findings Ledger, Active Hypotheses. These update on every loop.

This single-file approach allows an LLM agent to read the entire context in one go and update the volatile sections via surgical search-and-replace, compounding learning across iterations without bloating the token context.

## 2. Runbook
The runbook utilizes deterministic, read-only SSH wrappers (`HealthHttpServer.kt` and `scripts/db-query.sh`) to extract JSON/SQL states without risking production stability. *See the attached template for the exact commands.*

## 3. Money Model & KPIs
The ultimate goal is risk-adjusted realized PnL. The KPIs to operationalize this are:
-   **Realized PnL**: `SELECT SUM(realized_pnl) FROM decision_outcomes;`
-   **Win Rate**: `% of decision_outcomes where realized_pnl > 0`
-   **Average Win / Average Loss (Expectancy)**: `AVG(win) / ABS(AVG(loss))`
-   **AI Cost per Trade**: `SUM(cost_usd) in ai_call_audits / COUNT(DISTINCT decision_id)`
-   **Consensus Pass Rate**: `% of decisions that are not NoAction`
-   **Time-in-Market**: Total time holding a position.

## 4. Findings Ledger
A tabular scientific ledger tracking: `Date | Hypothesis | Change (Commit/Cycle) | Predicted KPI Effect | Measured KPI Delta | Result (Keep/Revert)`

## 5. Toward the Goal (First-Loop Priorities)
The bot has NEVER traded because the `0.6` `minAverageConfidence` gate is too high for uncalibrated models starting cold. To bootstrap the self-teaching flywheel, we must prioritize *starting to trade safely*.

**Immediate Fixes to Deploy (The Cold-Start Bootstrap):**
1.  **Lower the Confidence Gate**: In `core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt`, reduce `minAverageConfidence` from `0.6` to `0.55` temporarily to allow the `~0.59` confidence scores to pass.
2.  **Increase Trade Frequency**: Reduce `analysisCycleIntervalMinutes` from `240` (4 hours) to `60` (1 hour) or even `15` to accelerate the accumulation of the first 50 trades.
3.  **Expand the Universe**: 2 symbols (BTC, ETH) will take too long to generate 50 trades. Expand `TradingUniverse` to the top 10 liquid perpetuals.
4.  **Lower the Calibration Threshold**: In `AppConfig.kt`, reduce `minOutcomesForSelfTeaching` from `50` to `20` to start `SelfCalibrationWorker` self-calibration sooner.

Once the flywheel is spinning (i.e., we have enough outcomes to calibrate model trust and apply signal-type weighting), we can raise the confidence gate back to `0.6` to maximize profit.
```

---

### `docs/ultra/260529-investigation-context-doc/260529-gemini-context-doc-template.md`

```markdown
# MarketDump Investigation Context

## 1. System Model & Goal
**North Star:** EARN MAXIMUM MONEY (risk-adjusted realized PnL).
**Operating Phase:** Paper Trading (Bybit Demo).
**Pipeline:** Collectors -> AnalysisCycleWorker (240m) -> 3 AI Models -> DecisionEngineImpl (Consensus) -> TradeExecutor -> OutcomeReconciliationWorker -> SelfCalibrationWorker.
**Current Bottleneck:** 0 trades executed. AI consensus confidence (~0.59) is failing the `minAverageConfidence` (0.6) gate, preventing calibration.

## 2. Runbook (Data Extraction)

### A. Health & Container Status
Run from developer machine (SSH via Coolify wrapper):
```bash
ssh -i ~/.ssh/coolify_md root@<APP_IP> "curl -s http://localhost:8080/status | jq ."
```

### B. Recent Logs Extraction
Extract warnings/errors and info timeline from the Docker volume:
```bash
ssh -i ~/.ssh/coolify_md root@<APP_IP> "docker run --rm -v <APP_UUID>-marketdump-logs:/logs alpine tail -n 1000 /logs/app.jsonl | grep -E 'ERROR|WARN'"
```

### C. Database Metrics (Read-Only)
Execute the query wrapper script via SSH:
```bash
# Total Trades Executed
./scripts/db-query.sh "SELECT COUNT(*) FROM decisions WHERE decision_type != 'NoAction';"

# AI Confidence Distribution (to measure distance from 0.6 gate)
./scripts/db-query.sh "SELECT ai_provider, AVG(confidence_score), MIN(confidence_score), MAX(confidence_score) FROM analysis_results GROUP BY ai_provider;"

# Realized PnL (The North Star)
./scripts/db-query.sh "SELECT SUM(realized_pnl) FROM decision_outcomes;"

# AI Spend
./scripts/db-query.sh "SELECT SUM(cost_usd) FROM ai_call_audits;"
```

## 3. Money Model & KPIs
| KPI | Definition / SQL | Target Threshold |
| :--- | :--- | :--- |
| **Realized PnL** | Total net profit. `SUM(realized_pnl) FROM decision_outcomes` | > $0.00 |
| **Consensus Pass Rate** | % of cycles yielding a trade. `Trades / (Trades + NoActions)` | > 5% |
| **Win Rate** | % of trades with PnL > 0. | > 55% |
| **AI Cost / PnL Ratio** | AI Spend vs Net Profit. | < 0.20 |

## 4. Current State (Volatile Snapshot)
**Last Updated:** 2026-05-29
- **Realized PnL:** $0.00
- **Consensus Pass Rate:** 0% (Avg confidence: ~0.59)
- **Outcomes Collected:** 0 (Target for calibration: 50)
- **AI Spend:** ~$6/day (no return)

## 5. Findings Ledger & Active Hypotheses (Volatile)

| Date | Hypothesis | Change Deployed (Commit) | Predicted KPI Effect | Measured KPI Delta | Result |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 26-05-29 | `minAverageConfidence` (0.6) is too high for cold-start. | Decrease `minAverageConfidence` to 0.55. | Consensus pass rate goes from 0% to >5%. | [Pending] | [Pending] |
| 26-05-29 | 240m cycle and 2 symbols are too slow to reach 50 outcomes. | Cycle -> 60m, Universe -> 10 symbols, Threshold -> 20. | Trades/day increases >20x. | [Pending] | [Pending] |
```
