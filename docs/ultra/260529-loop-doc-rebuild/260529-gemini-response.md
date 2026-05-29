I have completed the deep research on the MarketDump codebase, analyzing the constraints in `AppConfig.kt` and `DecisionEngineImpl.kt`, the potential of the `non_actions` table, and the dormant `embeddings` memory layer. 

The v1 document was a static observer's notebook. The rebuilt v2 document transforms it into an **Experiment-Driven Control Loop Operating Manual** incorporating modern OPE (Off-Policy Evaluation), Champion/Challenger shadow deployments, Mem0/RAG, and Evolutionary configuration.

Since I am running in a read-only environment without direct file-write capabilities, here are the contents of the two requested files to be dropped into `docs/ultra/260529-loop-doc-rebuild/`:

---

### File 1: `docs/ultra/260529-loop-doc-rebuild/260529-gemini-findings.md`

```markdown
# MarketDump Rebuilt Loop Doc: Structure, Rationale & Roadmap

## 1. What Changed vs v1
The v1 doc structure (`context.md`, `current.md`, `ledger.md`, `kpis.sql`) successfully mapped the system but functioned as a static observer's notebook. It lacked the rigorous mechanics of an automated, self-improving agentic loop. 
The v2 rebuild merges these into a single, unified **Experiment-Driven Control Loop Operating Manual**.

**Key Architectural Shifts Integrated (2026 Modern Techniques):**
- **Control Loop Lineage:** Shifted from passive observation to an active OODA/AI-Scientist cycle (Observe -> Hypothesize -> Pre-check -> Shadow -> Promote).
- **Trustworthy Experimentation (Kohavi):** Anchored everything on ONE Overall Evaluation Criterion (OEC) – Risk-adjusted Realized PnL – paired with hard guardrails (Max Drawdown, Cost/PnL ratio).
- **Counterfactual Pre-checks (OPE):** Elevated `non_actions.hypothetical_outcome_percent` from an afterthought to a mandatory zero-risk safety check. We estimate candidate policy values before deploying them.
- **Memory as the Improving Substrate (MemOS):** Integrated the unused `embeddings` table (pgvector) and `AnalysisContext.retrievedExperiences`. Wiring RAG over past `decision_outcomes` is the highest-leverage signal quality multiplier.
- **Evolutionary Endgame:** Shifted the view of `AppConfig.kt` from "hardcoded constants" to a "strategy genome" ready for Multi-Armed Bandit (MAB) online selection and AlphaEvolve-style mutation.

## 2. Rationale for the Rebuilt Structure
A single, unified document (combining stable rules and volatile ledger) acts as the exact prompt for an AI agent managing the continuous improvement loop. It forces the agent to read the OEC, Protocol, Runbook, and active Hypotheses in one pass. This ensures that every change is treated as an isolated experiment with a predict-before-measure discipline.

## 3. Prioritized Roadmap: "Never Trades" -> "Max PnL"
1. **Bootstrap the Flywheel (Safety/Paper):** Expose `AppConfig.kt` knobs (`minAverageConfidence`, `analysisCycleIntervalMinutes`, `minOutcomesForSelfTeaching`) as environment variables. Lower the paper confidence gate to `0.55` and cadence to `60m` to force the first 50 trades and kickstart the `SelfCalibrationWorker`.
2. **Activate Off-Policy Evaluation (OPE):** Ensure `non_actions` is storing `hypothetical_outcome_percent` when the 0.6 gate blocks ~0.59 trades. Analyze this counterfactual PnL to empiricially prove if a gate-drop is +EV.
3. **Activate Episodic Memory (Mem0/RAG):** Populate the `embeddings` table with closed `decision_outcomes`. Inject similar past trade rationales into `AnalysisContext.retrievedExperiences` during `AnalysisCycleWorker` (continual learning).
4. **Implement Shadow Deployments (Champion/Challenger):** Run candidate configurations (like new signal thresholds) in shadow mode. Record decisions but do not pass them to `BybitTradeExecutorImpl`.
5. **Live Profit Maximization:** Re-tighten gates for `bybitMode=PRODUCTION`. Automate the loop to evolve the strategy genome via MAB.
```

---

### File 2: `docs/ultra/260529-loop-doc-rebuild/260529-gemini-context-doc-v2.md`

```markdown
# MarketDump Continuous Improvement Loop (v2)

> **Purpose:** This document is the operating manual for the MarketDump experiment-driven control loop. It operationalizes PDCA/OODA and the AI-Scientist cycle to autonomously maximize the system's primary goal.

## 1. The Goal (OEC) & Guardrails
- **Overall Evaluation Criterion (OEC):** Risk-adjusted Realized PnL. (Total `decision_outcomes.pnl_percent` relative to risk taken and AI cost).
- **Guardrails (Never Regress):**
  - **Max Daily Loss:** 3.0% (`AppConfig.maxDailyLossPercent`).
  - **Max Weekly Loss:** 7.0% (`AppConfig.maxWeeklyLossPercent`).
  - **AI Cost/PnL Ratio:** Must remain < 0.20 (Cost measured via `ai_call_audits`).
  - **Paper-Only Integrity:** `bybitMode=DEMO` must be strictly enforced for all tuning. Never loosen live safety to chase a metric.

## 2. The Experiment Protocol (The Loop)
Every change to MarketDump is a scientific experiment. Follow this rigorous discipline:
1. **Hypothesize:** Identify the bottleneck (e.g., `0.6` `minAverageConfidence` is blocking all trades). Predict the KPI effect. Define ONE variable to change.
2. **Off-Policy Evaluation (OPE) Pre-check:** Before deploying, query `non_actions.hypothetical_outcome_percent` to measure how *rejected* ~0.59 confidence trades would have performed. If the Expected Value (EV) of the counterfactual is < 0, abort the experiment. Zero trading risk.
3. **Shadow Deployment (Champion/Challenger):** Run the new candidate configuration alongside the live champion. Record hypothetical decisions without sending them to `BybitTradeExecutorImpl`.
4. **Promote-on-OEC:** If the shadow candidate beats the live champion on the OEC without violating guardrails, deploy it to the primary path.
5. **Measure & Keep/Revert:** Post-deployment, query the KPI runbook. Update the Findings Ledger.

## 3. Memory as the Improving Substrate (Mem0 / RAG)
The system possesses dormant episodic memory capability. Activating this is the biggest lever for long-term signal quality.
- **Mechanism:** `AnalysisCycleWorker` populates `AnalysisContext.retrievedExperiences` and `retrievedContextRefs`.
- **Implementation:** Wire RAG (Retrieval-Augmented Generation) over past `decision_outcomes` using the `EmbeddingRepository` and pgvector `embeddings` table. 
- **Continual Learning:** Provide the AI providers with their past successful/failed rationales on the same symbol/regime to avoid catastrophic forgetting and walk-forward drift.

## 4. The Strategy Genome & Evolutionary Endgame
The fields in `core/src/main/kotlin/com/marketdump/core/config/AppConfig.kt` (e.g., Line 31: `val minAverageConfidence: Double = 0.6`) constitute the bot's genome.
- **Enabler Fix:** Map `minAverageConfidence`, `minConsensusRatio` (L30), `analysisCycleIntervalMinutes` (L48), and `minOutcomesForSelfTeaching` (L41) to environment variables in `AppConfigLoader.kt`.
- **Endgame:** Utilize Multi-Armed Bandits (MAB) or evolutionary selection (AlphaEvolve) to mutate these environment variables automatically. Paper PnL acts as the fitness function.

## 5. Evals-in-CI & Agentic Observability
- **Production Failures as Evals:** Any bad trade, parsing flood (like the v5 DTO drop), or mis-calibration must be coded into an automated eval case that gates future PRs.
- **Trace to Training:** Use `telemetry_events` and `ai_call_audits` to build out-of-sample datasets for backtesting config changes. Monitor paper-vs-live drift.

## 6. Runbook & KPI Catalog (Extraction)
*Execute from the developer machine via Coolify wrapper.*

**A. Health & Deploy Status:**
```bash
# Check worker staleness and fallbacks (AI_PROVIDERS_UNAVAILABLE)
ssh -i ~/.ssh/coolify_md root@<HOST_IP> 'docker exec $(docker ps -qf name=<APP_UUID>) curl -s localhost:8081/status' | jq .
```

**B. Log Evals:**
```bash
# Extract error timelines
F=/var/lib/docker/volumes/<APP_UUID>-marketdump-logs/_data/app.jsonl
ssh -i ~/.ssh/coolify_md root@<HOST_IP> "grep -E '\"level\":\"(WARN|ERROR)\"' \$F | tail -40"
```

**C. SQL Runbook (Read-Only wrapper: `bash scripts/db-query.sh "<SQL>"`):**
```sql
-- OEC: Realized PnL & Expectancy
SELECT round(sum((payload->>'pnlAbsolute')::float)::numeric, 2) as pnl_usd_total, 
       round(avg(pnl_percent)::numeric, 3) as expectancy_pct 
FROM decision_outcomes WHERE exit_reason <> 'UNKNOWN';

-- Guardrail: AI Cost & Spend Cap
SELECT sum(cost_usd) FROM ai_call_audits WHERE timestamp >= date_trunc('day', now() at time zone 'utc');

-- OPE: Counterfactual Pre-check (Zero-risk gate tuning)
SELECT round(avg(hypothetical_outcome_percent)::numeric, 3) as avg_hypothetical_pct FROM non_actions;
```

## 7. Findings Ledger (Append-Only)
| Loop | Hypothesis / Goal | Change (Commit/Env) | Pre-check (OPE) | Measured KPI Delta | Result |
|---|---|---|---|---|---|
| L0 | AppConfig limits loop speed. | Env-map `minAverageConfidence`, `analysisCycleIntervalMinutes`, `minOutcomesForSelfTeaching`. | N/A | [Enabler] | ✅ Keep |
| L1 | 0.6 gate blocks ~0.59 consensus. Flywheel dead. | `minAverageConfidence` = 0.55 (PAPER ONLY) | Verify `non_actions` EV > 0. | Pass rate 0% -> >5%. First trades appear. | ⏳ Proposed |
| L1 | 240m cycle + 2 symbols too slow. | `analysisCycleIntervalMinutes` = 60, expand universe to 10. | N/A | Trades/day increases Nx. | ⏳ Proposed |
```
