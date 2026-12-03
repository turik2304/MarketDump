# MarketDump — Operating Manual (STABLE) · v2

> This is the **entry point**. Read it fully before running a loop. It is the system model + the experiment
> protocol + how to pull data + the KPI/guardrail catalog + the roadmap. Day-to-day numbers live in
> `current.md`; experiments in `ledger.md`; queries in `sql/`. Update this file only when the system or
> methodology changes.
>
> **v2 shift (vs v1):** v1 was an *investigate-and-tune notebook*. v2 is an **experiment control system** —
> every change is a scientific experiment with an OEC, guardrails, a pre-deploy counterfactual check, and a
> measured keep/revert. (PDCA/OODA + the agentic observe→hypothesize→experiment→analyze→publish loop.)

> **STATUS (2026-11-27; the ledger is authoritative over this STABLE doc): PROJECT CLOSED.** The operator applied
> the ADR-001 stop rule and decided to stop and archive (ledger row "PROJECT CLOSE", 2026-11-27). No loop is
> running, and none may start without a new ledger registration; that row gives the reopen conditions. This
> manual is kept as the record of how the loop was run. Sections 2, 3, 4, 10, 11 and 12 carry dated STATUS
> notes where the text below is stale. The production database and all its backups were deleted on 2026-11-27
> (ledger: PROJECT CLOSE ADDENDUM 1), so the runbook in section 5 and the SQL in `sql/` have nothing to run against.

## 0. North Star, OEC & Guardrails

**North Star:** earn maximum **risk-adjusted realized PnL**.

**OEC (Overall Evaluation Criterion)** — the single number every experiment is judged on:
> `expectancy_per_trade × trade_frequency − total_costs`, quality-weighted by drawdown.
> Proxy until a continuous equity series exists (gap #1; per-trade Sharpe/Sortino/realized-DD now in `kpis.sql` §8-9): **net realized PnL per week** with **profit factor ≥ 1.3** and
> **avg-win/avg-loss ≥ 1.2**. Never optimize a sub-metric (e.g. win rate, trade count) in isolation — they're gameable.

**Guardrails — already WIRED and enforced in code (`strategy/.../RiskManagerImpl.kt`); a change that regresses any of these is auto-rejected, not "monitored":**

| Guardrail | Limit (default) | Config | Enforced |
|-----------|-----------------|--------|----------|
| Max daily loss | 3.0% | `maxDailyLossPercent` | `RiskManagerImpl.kt:152` → `DAILY_LOSS_EXCEEDED` → TRADING_HALTED |
| Max weekly loss | 7.0% | `maxWeeklyLossPercent` | `:160` → `WEEKLY_LOSS_EXCEEDED` → TRADING_HALTED |
| Max risk / trade | 1.0% equity | `maxRiskPerTradePercent` | `:71` |
| Max position size | 5.0% equity | `maxPositionSizePercent` | `:80` |
| Max total exposure | 30% | `maxTotalExposurePercent` | `:90` |
| Max leverage | 3.0x | `maxLeverage` | `:97` |
| Per-symbol cooldown | 60 min | `cooldownMinutes` | `:61` (⚠ not restart-durable) |
| Stop-loss required | hard | — | `:66` |

8 fallback triggers exist (`core/.../Enums.kt`): `DAILY_LOSS_EXCEEDED`, `WEEKLY_LOSS_EXCEEDED`, `INSUFFICIENT_OUTCOMES`, `CALIBRATION_DRIFT`, `AI_PROVIDERS_UNAVAILABLE`, `DATA_SOURCE_UNAVAILABLE`, `EXCHANGE_INCIDENT`, `LIVE_UNDERPERFORMS_PAPER`. The last is the **paper→live promotion guard** — use it.

## 1. The experiment protocol (run this every loop)

```
HYPOTHESIZE   state the binding constraint on the OEC + ONE variable to change + predicted KPI delta (write to ledger BEFORE acting)
  ↓
PRE-CHECK     estimate the change's value from logged data BEFORE deploying — zero trading risk:
              • gate/threshold change → OPE on non_actions counterfactual (sql/kpis.sql §6): would the rejected trades have been +EV?
              • exit/sizing change     → recompute expectancy over closed decision_outcomes with the new rule
              if pre-check is ≤ 0 EV → abort, pick another hypothesis
  ↓
SHADOW        (when available) run the candidate as a challenger alongside the live champion; record its decisions
              without sending to BybitTradeExecutorImpl; compare on the OEC. (reversalShadowMode is the existing precedent.)
  ↓
PUBLISH       deploy ONE variable. Prefer an ENV change (fast) over a code change (see §7). Record commit SHA + deploy time.
  ↓
MEASURE       after the measurement window, run sql/kpis.sql windowed to [deploy_time, now]; compare to prediction
  ↓
KEEP/REVERT   beats OEC without breaching a guardrail → keep + fold learning into this doc. Else revert. Append result to ledger.
```

Discipline: **one variable per loop**, **predict before measure**, **attribute by commit + time window + cycleId**. Bootstrap (paper, permissive, learn) ≠ profit (live, strict, compound) — keep separate config profiles.

## 2. System model & the flywheel

Kotlin/JVM, Gradle multi-module. Bybit WS + Santiment → `market_events` → **AnalysisCycleWorker** (`analysisCycleIntervalMinutes`=240 code / **120** running via env; since `cd97ee5` builds a dense context via **`AnalysisContextBuilder`** — multi-TF klines + per-type windows + `MarketStructure` in `AnalysisContext.marketSnapshot`, replacing the old `findRecent(200)` tick dump) → 3 AI providers → `AnalysisResult` → **DecisionEngineImpl** consensus (≥2 providers, ≥`minConsensusRatio` 0.667 weighted, ≥`minAverageConfidence` 0.6) → `TradingDecision`(decisions) | `NoAction`(non_actions) → **BybitTradeExecutorImpl** (paper) → **OutcomeReconciliationWorker** (2m) → `DecisionOutcome` → **SelfCalibrationWorker** (daily; `minOutcomesForSelfTeaching`=50) → `model_performance` trust weights + `signal_calibrations`.

**The flywheel (this IS continual learning / RL-from-outcomes):** trade → outcome → calibration → better model trust → better trades. It has **never started** (0 trades all-time). Bootstrapping it is the whole game right now.

**STATUS (2026-11-27):** stale. The system traded on the demo account from 2026-06-01 to 2026-07-28: 200 decisions and 190 closed outcomes (37.9% win rate, -0.144% a trade, realised -$1,369.42). The committee was parked on 2026-07-28 and the project closed on 2026-11-27 (ledger: Loop 38, PROJECT CLOSE).

Key files: `core/.../config/AppConfig.kt` (knobs), `strategy/.../DecisionEngineImpl.kt` (consensus+exits), `strategy/.../RiskManagerImpl.kt` (guardrails), `core/.../config/StaticTradingUniverse.kt` (BTC,ETH), `app/.../{AnalysisCycleWorker,AnalysisContextBuilder,OutcomeReconciliationWorker,SelfCalibrationWorker}.kt`, `core/.../api/KlineProvider.kt` → `bybit/.../market/BybitKlineProvider.kt`, `bybit/.../BybitTradeExecutorImpl.kt`.

## 3. Money funnel — find the binding constraint each loop

```
data quality → signal quality (conf) → consensus pass rate → trades/day
  → expectancy (win% × avg-win − loss% × avg-loss) → − costs (AI + fees + funding) → net PnL → risk-adjusted
```
**Constraint #1 (now): pass rate = 0** (conf ~0.59 < 0.6 gate) → 0 trades. **Loop 5 refined this:** the upstream sub-constraint is *signal quality* — the AI was context-starved (~2 min of ticks, no candles/structure), not merely gate-blocked. Addressed in `cd97ee5` (Loop 6, context enrichment); re-measuring.
**Constraint #2 (latent, CRITICAL once it trades): the exit math is structurally unprofitable.**
- SL distance = `maxRiskPerTradePercent / maxPositionSizePercent` = 1.0/5.0 = **20% price move** (`DecisionEngineImpl.kt:243`).
- TP = fixed **+3%** fallback because `targetPrice` is always passed null (`:257`, resolved to `entry×1.03`/`×0.97` at `:294`/`:311`).
- ⇒ per trade you **risk ~1% equity to make ~0.15% equity** → reward:risk ≈ **1:6.7** → breakeven win rate ≈ **87%**. Negative skew: many tiny wins, occasional large losses.
- **Fix (high PnL leverage):** volatility-adaptive (ATR-based) TP/SL + partial-TP + trailing stop. Code already flags this: *"Exit strategy (partial TP + trailing stop) deferred to Phase 2"* (`BybitTradeExecutorImpl.kt:35`). Do not run live until exits are fixed.

**STATUS (2026-11-27):** both constraints are history. Decisions began on 2026-06-01 (Loop 6), and ATR-based exits at a 1.6 reward-to-risk replaced the fixed 20% / 3% bracket on 2026-06-02 (Loops 8 and 12); partial and trailing exits were not built. The constraint the loop then found was the absence of a directional edge: the 190 outcomes won 37.9% of the time, where a coin flip through the same bracket wins 38.9% (ledger: PROJECT CLOSE).

## 4. KPI & guardrail catalog → `sql/kpis.sql`, `sql/health.sql`

OEC inputs (computable): realized PnL (`decision_outcomes.pnl_percent` + jsonb `pnlAbsolute`), win rate (`>0.2%` epsilon), expectancy, profit factor, avg win/loss, trade count, duration, AI cost/trade & cost/PnL (join `ai_call_audits` by `cycle_id`), consensus pass rate, per-model trust, per-signal hit rate.
**Now computable** (from `decision_outcomes.portfolio_equity_at_close` ordered by `closed_at` — a per-closed-trade equity series): Sharpe/Sortino + realized max drawdown → `kpis.sql` §8-9. **Still NOT isolated:** intra-trade / continuous-equity drawdown (per-trade granularity only), fees/slippage/funding. See §10.
**STATUS (2026-11-27):** `portfolio_equity_at_close` includes the demo wallet's own 1 BTC and 1 ETH, so the `kpis.sql` section 9 drawdown measures BTC's price as much as the strategy: it reads -$9,950 where realised PnL fell $2,553.60 at most. Use cumulative `pnlAbsolute` for drawdown. The per-trade Sharpe in section 8 is unaffected (ledger: PROJECT CLOSE, correction 1).
**payload probe:** `SELECT jsonb_typeof(payload) FROM decision_outcomes LIMIT 1;` (expect `object` → `payload->>'x'`; if `string` → `(payload #>> '{}')::jsonb ->> 'x'`).

## 5. Runbook — extract everything from the running service

Constants: `root@<HOST_IP>`, key `~/.ssh/coolify_md`; app uuid `<APP_UUID>`; DB prefix `<DB_UUID>`; log volume `<APP_UUID>-marketdump-logs`; health `:8081` (0.0.0.0 in Docker, not host-published → `docker exec`).
```
# deploy/health
mcp__coolify__get_application uuid=<APP_UUID> ; mcp__coolify__deployment action=list_for_app uuid=…
ssh … 'docker exec $(docker ps -qf name=<APP_UUID>) curl -s localhost:8081/status' | jq .   # workers/fallbacks/portfolio/quota (app must be UP)
# logs (volume survives restarts; holds all sessions — window by the new container start time)
F=/var/lib/docker/volumes/<APP_UUID>-marketdump-logs/_data/app.jsonl
ssh … "grep -oE '\"level\":\"[A-Z]+\"' $F | sort | uniq -c"   # level counts
ssh … "grep -E '\"level\":\"(WARN|ERROR)\"' $F | tail -40"     # problems
# DB (read-only)  →  bash scripts/db-query.sh < sql/kpis.sql   /   < sql/health.sql
```
`/readyz` 503 if any worker stale (analysis-cycle 12h, outcome-reconciliation 6m, self-calibration 36h, market-event-persistence 5m) or TRADING_HALTED/AI_PROVIDERS_UNAVAILABLE. 32 telemetry EventTypes in `telemetry_events`.

**MANDATORY log scan every OBSERVE — `telemetry_events` is NOT the full error picture.** Many WARN/ERROR are emitted only to the app **log stream** and never persisted to `telemetry_events`, so a clean `health.sql §3/§4` does **not** mean healthy. Always read the live log and scan it:
```
mcp__coolify__application_logs uuid=<APP_UUID> lines=200   # ssh/docker-exec is usually permission-denied → use this MCP tool
```
Scan the output for: `ERROR`, `WARN`, **`10002`/`recv_window`** (Bybit signed-REST clock-skew — `BybitRestClient`/`BybitTradeExecutorImpl`, **log-only**), `PROVIDER_FAILED`, `OutOfMemory`/OOM, WS reconnect storms, Santiment `429`. **Known log-only blocker:** Bybit `10002` when the container clock drifts > `recvWindow` (5 s) from Bybit server time → silently breaks order placement *and* outcome reconciliation while telemetry/`/healthz` stay green. Treat the log stream as authoritative for infra/exchange errors; cross-check counts with the DB, never the reverse.

## 6. Memory subsystem (RAG) — live path STUBBED; explored offline + currently DE-PRIORITIZED (see ledger)

The infra exists but is **not wired** (verified): the unused `EmbeddingProvider` seam was **removed in the Loop-38 cleanup (2026-07-28)** — a future RAG increment must reintroduce it; `KnowledgeRetriever` has **no implementation**; `embeddings.vectorData` is a **text** column (not pgvector yet); `AnalysisContext.retrievedExperiences`/`retrievedContextRefs` are **never populated** (`AnalysisCycleWorker.kt:269` builds the context without them), so the AI runs with **no memory of past trades**.
**Wire it (continual-learning lever):** (1) implement `KnowledgeRetriever` + an embedding provider; (2) on each `DecisionOutcome`, embed `{market regime, signals, rationale, outcome}`; (3) in `AnalysisCycleWorker.analyzeSymbol`, retrieve K most-similar past situations and set `retrievedExperiences` so `AiPromptBuilder` feeds the model its own prior wins/losses on similar setups; (4) move `embeddings` to a real pgvector column for ANN search. This is the Mem0/MemRL pattern — episodic memory + retrieval as the improvement substrate.
**STATUS (2026-06-16 — the ledger is authoritative over this STABLE doc):** the live path is still dormant (the wiring description above HOLDS), but RAG-as-an-**entry-gate** was built eval-only in `:app:decisionReplay` (`ragmemory` / `-veto` / `-discount`, Loops 27/32/33) and is **EXHAUSTED** — veto AND discount both FAIL the pre-registered bar offline (same-direction memory cannot gate a regime turn: recovery winners carry conviction indistinguishable from same-regime losers). Loops 35–36 then reframed the bottleneck: the realized directional edge is **beta/trend, not AI prediction** (committee herded κ≈1 / effective N≈1; candidate-set selection ≈ 0 + restraint ≈ wash) ⇒ the productive lever is entry-**TIMING** (trend-align), not memory or vote-aggregation. So the wire-it plan above is a **deferred continual-learning bet, NOT the current top lever** — revisit only under a fresh thesis (memory as a position-timing / sizing signal, not a same-direction entry veto). Ledger §§Loop 27/32/33/35/36.

## 7. Strategy genome, env-knob enabler & evolutionary endgame

The behavior-governing knobs are the **genome**. Today they are **hardcoded defaults** — only mode/AI/telemetry flags are env-mapped (`AppConfigLoader.kt`); **none of the trading thresholds are**. So every experiment needs a code change + redeploy.
**P0 enabler — env-map these** (then experiments are Coolify env changes, minutes not deploys): `minAverageConfidence`, `minConsensusRatio`, `analysisCycleIntervalMinutes`, `minOutcomesForSelfTeaching`, `maxDailyLossPercent`, `maxWeeklyLossPercent`, `cooldownMinutes`, `maxRiskPerTradePercent`, `maxPositionSizePercent`, `reversalConfidenceThreshold`.
**Endgame (automate the loop):** treat the genome as the search space; **paper PnL / OEC = fitness**; use a **multi-armed bandit** for online threshold/cadence selection (adaptive, auto-rollback), and an **AlphaEvolve-style** propose→evaluate→select loop (LLM mutates config, the ledger/backtest is the automated evaluator). The manual loop in this doc is the human-in-the-loop precursor.

## 8. Evals-in-CI & observability

Every production failure becomes a regression eval that gates deploys (started: the strict-DTO tests after the `lastPrice` flood). Turn mis-calibrations, bad trades, parse drops into eval cases run in CI. Production traces (`telemetry_events`, `ai_call_audits`, `analysis_results`) are the eval/backtest dataset. Operating cadence: per-loop (this doc), and a periodic guardrail review.

## 9. Invariants & safety (never violate to chase the OEC)
- **`bybitMode=DEMO` is the only real paper gate** (`tradingMode` is metadata). Verify before any permissive experiment.
- **PR/preview deploys use PRODUCTION Bybit keys → real money.** Iterate via direct-to-`main`, never PR previews, until that env split is fixed.
- `[PAPER-ONLY]` knobs (lowered gate, faster cadence, bigger universe, lower calibration floor) must never enter a live profile.
- AI daily spend cap (`MARKETDUMP_AI_DAILY_SPEND_CAP_USD`) halts cycles when hit — watch when shortening cadence.
- Goodhart: the OEC must stay non-gameable; guardrails are the backstop. Non-stationarity: recalibrate on a rolling window (walk-forward), don't overfit a short window.

## 10. Known gaps (block full measurement / profit)
1. **PARTIAL:** a per-closed-trade equity series exists (`portfolio_equity_at_close`) → Sharpe/Sortino/realized max-DD now computed in `kpis.sql` §8-9. Still missing a per-*cycle* continuous series (`portfolio_snapshots`) for intra-trade/continuous drawdown.
2. Fees not isolated (`feesUsd` null) — parse Bybit `execFee`.
3. Slippage never captured (`slippageBps` null) — compute in reconciler.
4. `model_performance.sharpe_ratio`/`max_drawdown_percent` columns never written.
5. No cycle counter → consensus-pass-rate approximate. Count `CYCLE_STARTED`.
6. Money fields jsonb-only → promote to columns for indexed aggregation.
7. Funding cost not attributed to positions.
8. **Exit reward:risk flaw** (§3) — fixed +3% TP vs 20% SL; needs adaptive/partial/trailing exits.
   STATUS (2026-11-27): replaced by ATR-based TP/SL in Loops 8 and 12; partial and trailing exits were not built.
9. RAG stubbed (§6). 10. Cooldown not restart-durable.

## 11. Roadmap: never-trades → bootstrap → maximize PnL
- **Phase A — Enable fast loops:** env-map the genome (§7 P0). *(no KPI move; unlocks everything)*
- **Phase B — Bootstrap the flywheel (PAPER):** OPE pre-check on non_actions → if +EV, lower gate to ~0.55, cadence ~60m, expand universe, calibration floor ~20. Goal: first outcomes + calibration spinning.
- **Phase C — Make trades profitable:** fix exits (adaptive ATR TP/SL + partial/trailing, §3/gap #8); wire RAG memory (§6); close measurement gaps (#1–3).
- **Phase D — Automate & scale:** shadow/challenger + bandit threshold selection; evolutionary config search; only then consider `LIVE` with strict profile + `LIVE_UNDERPERFORMS_PAPER` guard.

**STATUS (2026-11-27):** superseded by the ledger. The project is closed and nothing on this roadmap is pending (ledger: PROJECT CLOSE).

## 12. Autonomous operation — running the loop

**STATUS (2026-11-27):** do not launch the prompt below. No loop may run until the reopen conditions in the ledger's PROJECT CLOSE row are met and a new registration is ledgered. This section is kept as the record of how the loop was operated.

**State lives in FILES, not the conversation.** Each iteration re-reads `AGENTS.md` plus `docs/ops/loop/{README,context,current,ledger}.md`, so **compaction is lossless for the loop** — losing chat history doesn't lose loop state. That's the whole point of the doc-driven design.

**Default = attended, one iteration at a time.** Start a fresh task/session in this repository, let the agent finish one observe→hypothesize→pre-check→publish/measure step, review the proposed production boundary, then begin the next iteration. Product context limits and compaction controls change over time; correctness must never depend on a particular model name, context-window size, slash command, or plugin version.

**Codex desktop:** use a normal project task for attended work. Create a separate task, goal, heartbeat, cron job, or other automation only when the operator explicitly asks. A recurring monitor should inspect and report by default; it must not push `main`, deploy, edit production env, or change trading behavior unless that exact mutation was separately authorized and hard-gated.

**Claude Code:** `/loop`, `/goal`, `/compact`, and scheduling features may be used as interface conveniences when available, but they do not change the experiment protocol or grant production authority. Start long work in a fresh session and re-read the state files after compaction.

**Unattended boundary:** because a push to `main` deploys production and this system can influence trading behavior, unattended work is monitoring-only by default. Never use PR/preview deploys as a workaround—the preview environment is real-money-sensitive. Any future mutation-capable automation must first have hard technical gates for DEMO mode, one-variable attribution, rollback, and operator approval.

**Hard rails for every run:** paper only (`bybitMode=DEMO`); never loosen a live guardrail or move a `[PAPER-ONLY]` knob into live; **ask a human before any real-money, destructive (DB truncate / data loss), push-to-production, or live-promotion action**; one experiment at a time; obey the §1 protocol.

**Agent-neutral launch prompt (paste into a fresh task/session):**
```
Read AGENTS.md, docs/ops/loop/README.md, docs/ops/loop/context.md, docs/ops/loop/current.md, and docs/ops/loop/ledger.md, then run ONE iteration of the MarketDump improvement loop:
pick the next experiment from docs/ops/loop/ledger.md and follow the protocol (OEC + guardrails, OPE/backtest pre-check,
ONE variable, predict-before-measure). Execute it PAPER-ONLY — bybitMode=DEMO, prefer env-knob changes over
code, never loosen live safety, and ASK ME before any real-money, destructive, push-to-production, or live-promotion action.
Record results in docs/ops/loop/current.md + docs/ops/loop/ledger.md. If measurement needs time, report the exact maturity condition and wait or schedule monitoring only when explicitly requested.
```
For milestone work, put the measurable stopping condition directly in the prompt (for example, "stop when the non_actions OPE shows rejected-trade EV > 0 over ≥30 samples").
