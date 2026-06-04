---
status: accepted
date: 2026-03-27
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-001: Multi-Source Automated Crypto Trading System with Self-Teaching Decision Engine

## 1. Context

### 1.1 Problem Statement

We want to build an automated system that mimics a professional crypto investor's decision-making:

1. **Collect data** from multiple sources (on-chain metrics, social signals, market data, news).
2. **Analyze and interpret** data using multiple AI/LLM models.
3. **Make trading decisions** via consensus with strict risk management.
4. **Track outcomes** and continuously improve through a self-teaching feedback loop.
5. **Accumulate experience** — a knowledge base of decisions, rationale, and actual results that evolves over time.

Goal: **maximize returns with controlled risk**, preferring guaranteed moderate profit over high-risk/high-reward.

### 1.2 Constraints

- Console application (no UI in MVP).
- Kotlin/JVM — pure JVM application, no Android dependencies.
- Budget-conscious: prefer free tiers and cost-effective API plans (~$500-600/month target).
- Real money at stake — every decision must be justified, logged, and auditable.
- Mandatory paper trading phase (30+ days) before live trading.
- **Decision horizon:** Medium-term (4-hour analysis cycles, 1-7 day positions). Not high-frequency.

### 1.3 Cost of Inaction

Without a structured system, manual crypto trading relies on emotional decisions, incomplete data analysis, and no learning from past mistakes. The opportunity cost is missed profitable signals plus the risk of impulsive trades without proper risk management.

Conversely, the cost of **premature action** — building a complex system before proving edge — is accelerated, systematized loss and avoidable operational risk. Paper trading addresses this.

---

## 2. Decision Drivers

1. **Multi-source signal triangulation** — No single data source is reliable alone. On-chain, social, market, and news signals must corroborate each other.
2. **AI consensus with risk gates** — Multiple LLMs must agree before any trade. Hard risk limits cannot be overridden by AI.
3. **Self-teaching capability** — The system must learn from every decision outcome, adjusting signal weights, model trust, and retrieval relevance over time.
4. **Auditability** — Full trace for every decision: which signals triggered it, which models agreed, risk assessment, and outcome.
5. **Modular independence** — Each data source, AI provider, and system component must be independently replaceable. No vendor lock-in.
6. **Cost efficiency** — Batch queries, cache aggressively, use expensive models only for critical decisions.
7. **Safety-first execution** — Paper trading mandatory before live. Stop-losses mandatory. Loss limits halt trading automatically.
8. **Hybrid knowledge retrieval** — Combine structured queries (SQL) with vector similarity (pgvector) rather than pure RAG. Provider-agnostic embeddings.
9. **Asset universe discipline** — Trade only top assets by liquidity with minimum venue depth and listing age. Exclude memecoins, leveraged tokens, and illiquid pairs.

---

## 3. Options Considered

### Option A: Monolithic Pipeline

Single application with all components in one process. Linear flow: Collect → Analyze → Decide → Execute. Simple deployment, shared memory. Coupling makes it hard to extend or test independently.

### Option B: Modular Monolith with Event Bus

Separate Gradle modules with strict interface boundaries, communicating via in-process `SharedFlow` event bus. Each module implements a `core` interface. DI (Koin) assembles everything in a single JVM process.

### Option C: Microservices with Message Queue

Each component as a separate service. Communicate via Kafka/Redis Streams. Independent scaling and deployment. High operational overhead for a solo developer.

### Comparison

| Driver | A: Monolithic | B: Modular Monolith | C: Microservices |
|---|---|---|---|
| Signal triangulation | Tightly coupled | Each source is a `DataCollector` module; event bus merges | Cross-service correlation adds latency |
| AI consensus | Simple but entangled | `ai-engine` orchestrates via interfaces | Network overhead |
| Self-teaching | Entangled with trading logic | Separate `learning` subsystem | Clean but deployment complexity |
| Auditability | Single DB, simple | Single DB, clean boundaries | Distributed tracing needed |
| Modular independence | Poor | Strong — `core` interfaces only | Strongest but overkill for team size |
| Cost efficiency | Lowest | Low (single JVM) | Highest — multiple services, broker, monitoring |
| Safety-first | Works | Risk manager as hard gate | Distributed risk checks harder |
| Hybrid retrieval | Works | `storage` module owns SQL + vector | Overkill at this scale |

---

## 4. Decision

**Option B: Modular Monolith with Event Bus.**

Every system component is a separate Gradle module exposing only interfaces defined in `core`. Modules communicate via `SharedFlow` event bus within a single JVM process. Koin assembles everything in `app`.

**Why:** Best balance of modularity, simplicity, and cost for a solo-developer project. Modules are independently testable and replaceable without the operational overhead of distributed systems.

---

## 5. Data Sources

### 5.1 Source Priority Matrix

| Source | Data Type | Latency | Cost | Priority |
|--------|-----------|---------|------|----------|
| Bybit WS + REST | Price, volume, trades, order book, derivatives | Real-time | Free | P0 |
| Santiment (Business Max) | On-chain, social, dev metrics | Real-time | $399/mo | P0 |
| Telegram (TDLib) | News, whale alerts, sentiment | Near real-time | Free | P1 |

### 5.2 Santiment API

- **Protocol:** GraphQL exclusively
- **Plan:** Business Max ($399/mo) — real-time access, 80K calls/month, 4K calls/min
- **Why Business Max:** Cheaper plans have 30-day data lag — unusable for automated trading
- **Coverage:** 1,000+ metrics, 2,800+ assets, 75M+ labeled ETH addresses
- **Details:** See [ADR-002](002-santiment-integration.md)

### 5.3 Bybit API v5

- **Protocol:** REST + WebSocket
- **Cost:** Free
- **Roles:** (1) Real-time price data via WebSocket, (2) Trade execution via REST
- **Environment:** Demo (`api-demo.bybit.com`) for paper trading, Production for live
- **Details:** See [ADR-003](003-bybit-integration.md)

### 5.4 Telegram (TDLib)

- **Approach:** TDLib client API via dedicated Telegram account
- **Why TDLib over Bot API:** Bot API cannot read public channels without admin rights
- **Coverage:** 20-35 curated channels (whale alerts, macro, exchange announcements)
- **Details:** See [ADR-004](004-telegram-integration.md)

### 5.5 Excluded: Twitter/X API

Not included in MVP. Santiment already aggregates Twitter data in social metrics. Twitter API pricing ($200+/mo) is prohibitive. Telegram channels repost key tweets with 1-5 min delay.

---

## 6. Data Collection & Event Model

### 6.1 Pipeline Architecture

```
[Santiment Collector] ---|
[Bybit Collector]     ---|---> [Event Bus (SharedFlow)] ---> [Storage Engine]
[Telegram Collector]  ---|                               |
                                                         +--> [Analysis Engine]
                                                         +--> [Risk Manager]
```

Each collector implements `DataCollector`:

```kotlin
interface DataCollector {
    val source: DataSource
    suspend fun start()
    suspend fun stop()
    fun events(): SharedFlow<MarketEvent>
}
```

### 6.2 Unified Event Model — `MarketEvent`

```kotlin
sealed interface MarketEvent {
    val id: String
    val timestamp: Instant
    val source: DataSource

    data class PriceUpdate(...)       : MarketEvent
    data class OnChainMetric(...)     : MarketEvent
    data class NewsSignal(...)        : MarketEvent
    data class SocialMetric(...)      : MarketEvent
    data class CandleUpdate(...)      : MarketEvent
    data class LiquidationEvent(...)  : MarketEvent
    data class DerivativeMetric(...)  : MarketEvent
}
```

### 6.3 Storage

**PostgreSQL + pgvector** — single DB for relational data and vector embeddings.

| Table | Purpose |
|-------|---------|
| `market_events` | Raw normalized events from all sources |
| `price_snapshots` | OHLCV candle data for backtesting |
| `analysis_results` | AI model interpretations |
| `decisions` | Trading decisions with rationale |
| `decision_outcomes` | Actual P&L results |
| `embeddings` | Vector embeddings for similarity search |
| `model_performance` | Per-model accuracy tracking |
| `signal_calibration` | Empirical signal accuracy history |

ORM: **Exposed 1.0** (Kotlin-native, DSL-based, type-safe).

---

## 7. AI Analysis Engine

### 7.1 Multi-Model Architecture

```
                    +--> [OpenAI Provider]    --+
[MarketEvent] ---> [AI Router] --+--> [Anthropic Provider] --+--> [Aggregator] ---> [AnalysisResult]
                    +--> [Google Provider]    --+
```

### 7.2 Provider Interface

```kotlin
interface AiAnalysisProvider {
    val name: String
    val modelId: String
    suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult
    suspend fun assessRisk(decision: ProposedDecision): RiskAssessment
}
```

### 7.3 Provider Strategy

| Provider | Role | When |
|----------|------|------|
| OpenAI | Primary workhorse | Frequent analysis, news filtering |
| Anthropic | Deep reasoning | Critical decisions, risk assessment |
| Google | Cost-effective baseline | Backup + comparison |

**Note on model IDs:** Specific model identifiers are configured per `AiAnalysisProvider` implementation, not pinned in this ADR — they evolve with provider releases and would otherwise create constant doc drift. See current selections in the active provider /spec and `AppConfig`.

**Security note:** Sending portfolio context to third-party LLMs may expose positions and strategy. Minimize sensitive data in prompts. Never include API keys or account identifiers.

### 7.4 Per-Cycle Consensus Contract

For each symbol that enters analysis in a cycle (cooldown / event-freshness gates may skip symbols upstream — see `AnalysisCycleWorker.kt:113-136`), every configured `AiAnalysisProvider` instance receives the full `AnalysisContext` and produces an `AnalysisResult` independently. `AnalysisCycleWorker` (`app/.../AnalysisCycleWorker.kt:163-182`) fans out to all providers via async; failed providers are dropped from the cycle but trigger `AI_PROVIDERS_UNAVAILABLE` only when *all* providers fail across all symbols (`AnalysisCycleWorker.kt:152-157`). `DecisionEngineImpl` (`strategy/.../DecisionEngineImpl.kt:44-126`) deduplicates to the latest result per `modelId`, derives one directional vote per provider, requires ≥2 providers and ≥`minConsensusRatio` directional agreement, plus ≥`minAverageConfidence` average across the agreeing votes.

Per-task model routing (e.g., "use only OpenAI for news filtering, all three for deep analysis") was the original design but was not implemented; the simpler all-providers-per-eligible-symbol contract proved sufficient and avoids accidental single-model dependence. Pinned by `DecisionEngineConsensusTest` and `AnalysisCycleWorkerTest`.

**Note on correlated model failure:** 2/3 consensus is not true independence if models rely on similar reasoning patterns. Mitigate by using diverse prompting strategies and monitoring model agreement rates — if models agree >90% of the time, the consensus adds no value.

---

## 8. Decision Engine

### 8.1 Pipeline

```
[Analysis Results] → [Signal Aggregator] → [Consensus Check]
                                                  |
                                         (>=2/3 models agree?)
                                             YES    NO → Log & Skip
                                              |
                                         [Risk Assessment]
                                              |
                                         (risk <= threshold?)
                                             YES    NO → Log & Skip
                                              |
                                         [Position Sizer]
                                              |
                                         [Decision Record]
                                              |
                                         [Execute / Paper Trade]
```

### 8.2 Consensus Rules

- **Strong signal:** 3/3 models agree, confidence > 0.7 each
- **Moderate signal:** 2/3 models agree, average confidence > 0.6
- **Weak/No signal:** anything else → no trade

### 8.3 False Non-Action Risk

Over-conservative thresholds can systematically miss profitable trades. Track "non-trade" outcomes: when the system considered but rejected a trade, record what would have happened. If non-trades consistently would have been profitable, thresholds may be too tight.

---

## 9. Risk Management

### 9.1 Hard Rules (Non-Negotiable, Cannot Be Overridden by AI)

| Rule | Value |
|------|-------|
| Max position size | 5% of portfolio |
| Max total exposure | 30% of portfolio |
| Max daily loss | 3% → halt 24h |
| Max weekly loss | 7% → halt 1 week |
| Stop-loss | Always required |
| Max risk per trade | 1% of portfolio |
| Min consensus | 2/3 models |
| Min confidence | 0.6 average |
| Cooldown period | 1h between same-symbol decisions |
| Max leverage | 3x (hard limit in code) |

### 9.2 Position Sizing (Conservative Kelly)

```
Position Size = (Portfolio × Max Risk Per Trade) / (Entry Price - Stop Loss Price)
Capped by: min(calculated, portfolio × maxPositionSize)
```

### 9.3 Portfolio Correlation

Correlated positions (same sector, same narrative, same chain ecosystem) count as combined exposure for risk purposes. If >3 positions correlate, reduce per-position size.

### 9.4 Paper Trading Phase

Mandatory 30+ days before live trading. All decisions logged as if real. P&L tracked virtually. Risk parameters validated. Model performance benchmarked.

### 9.5 Asset Universe Policy

| Rule | Value |
|------|-------|
| Eligible assets | Top-30 by market cap and liquidity |
| Minimum listing age | 90 days |
| Minimum Bybit venue depth | $500K within 2% of mid price |
| Excluded categories | Memecoins, leveraged tokens, rebasing tokens |
| Primary instrument | USDT perpetual futures |

---

## 10. Business Operating Model & Governance

### 10.1 Autonomy Phases

| Phase | Mode | Human Role |
|-------|------|-----------|
| 1-3 | Paper trading (decision-support) | Review all decisions in logs daily |
| 4 | Supervised live | Manual approval for trades >2% portfolio. Operator reviews all trades within 4h |
| 5 | Full automation | After 90 days profitable live trading. Operator reviews daily summary |

### 10.2 Fallback Criteria

| Trigger | Fallback Action | Who Decides |
|---------|----------------|-------------|
| Daily loss >3% | Halt trading 24h | Automatic |
| Weekly loss >7% | Halt trading 1 week | Automatic |
| Self-teaching <50 outcomes | Frozen-policy mode (defaults only) | Automatic |
| Calibration drift >30% from defaults | Human review required before re-enabling | Operator |
| AI providers unavailable | Deterministic risk-only mode (no new trades) | Automatic |
| Santiment unavailable | Stale data + raised thresholds (confidence 0.8) | Automatic |
| Exchange incident | Alert-only mode (no execution) | Automatic |
| Live → Paper regression | If live trading underperforms paper by >5% over 30 days | Operator |

### 10.3 Kill Criteria

If paper trading fails to beat buy-and-hold BTC after 90 days of operation, simplify the system or halt development. Ongoing API costs without demonstrated edge are not justified.

### 10.4 Architecture Review Triggers

Revisit modular monolith decision when any of:
- Second exchange added
- Team grows beyond 1 person
- Live capital exceeds $50K
- Regulatory scope changes (e.g., managed funds, not personal)
- Self-teaching modifies live behavior beyond bounded parameters

---

## 11. Self-Teaching & Knowledge System

### 11.1 Feedback Loop

```
[Decision Made] → [Outcome Tracked] → [Experience Scored]
        ↑                                      |
        |              +-----------------------+
        |              v
   [Better Decisions] ← [Knowledge Base Updated]
                       ← [Signal Weights Adjusted]
                       ← [Model Trust Recalibrated]
```

### 11.2 Knowledge Retrieval (Narrowed Scope)

> **Decision update (2026-04-05):** Reduced from broad RAG to narrow, targeted retrieval after research showed that (1) embeddings over raw time-series/regime data are ineffective — SQL is better, (2) the corpus is too small for hybrid BM25+vector to matter, (3) structured metadata filters solve most retrieval needs. Full rationale in research session notes.

**Two memory collections, not general RAG:**

| Collection | What's stored | Retrieval method |
|---|---|---|
| **Decision case memory** | Normalized "case card" per completed trade: rationale summary, outcome, key metrics | Metadata filter (symbol, regime, time range, outcome quality) → pgvector re-rank |
| **News memory** | Curated news/Telegram items with extracted entities | Metadata filter (symbols[], event_type, source, time range) → pgvector re-rank |

**Structured queries remain pure SQL:**

| Query Type | Method | Example |
|---|---|---|
| Metric-based lookup | SQL + materialized views | "Last time MVRV > 3.5 for BTC" |
| Signal pattern match | SQL temporal joins | "When Whale Accumulation + FOMO Top fired together" |
| Hit rate / calibration | SQL window functions | "Signal X hit rate over rolling 90 days" |

**Not embedded** (use structured features instead):
- Raw time-series metrics — SQL with window functions
- Market regime snapshots — stored as numeric feature vectors, not prose embeddings
- Raw verbose AI reasoning — embed normalized case cards only

**Retrieval gating:** No retrieval until 50+ labeled decision outcomes exist. Before that threshold, the system operates in frozen-policy mode with no experience-based context injection.

### 11.3 Embedding Model

```kotlin
interface EmbeddingProvider {
    suspend fun generateEmbedding(text: String): FloatArray
}
```

Provider-agnostic interface. Not tied to any vendor.

| Phase | Model | Rationale |
|-------|-------|-----------|
| Default | OpenAI `text-embedding-3-large` (3072 dims) | Best general-purpose quality at negligible cost (~$0.10/month at system scale) |
| Upgrade | Voyage AI `voyage-finance-2` (1024 dims) | +7% on finance retrieval benchmarks — switch if retrieval eval shows quality matters |

At ~50 embeddings/day, model cost is irrelevant (<$1/month for any provider). Optimize for quality, not cost.

### 11.4 What Gets Embedded

| Content | When | Purpose |
|---------|------|---------|
| Decision case card (normalized rationale + outcome summary) | After outcome recorded | Find similar past decisions |
| News item (processed text + extracted entities) | After price impact confirmed | Find similar news events |

**Case card format** (what gets embedded — not raw AI output):
- Symbol, direction, time horizon
- 2-3 sentence rationale summary
- Key triggering signals
- Outcome: PnL%, duration, exit reason
- Market conditions at entry

### 11.5 Self-Calibration Mechanisms

Phase 3a ships the self-calibration worker. This section is its durable contract.
Follow-up specs may tune coefficients without amending this ADR; the shape of the
contract is what's fixed here.

#### 11.5.1 Inputs and Gating

Eligible outcomes:

- `DecisionOutcome.closedAt >= AppConfig.calibrationDecisionsAfter` (when set — otherwise no cutoff). Operators set this to the ship-time of Phase 2b real providers to exclude stub-era outcomes from learning.
- `DecisionOutcome.closedAt >= now() - AppConfig.calibrationWindowDays` (rolling window, default 90 days).
- `DecisionOutcome.tradingMode ∈ {PAPER, LIVE}`.

**Frozen-policy gate (reader-side):** the worker MAY persist snapshots below `AppConfig.minOutcomesForSelfTeaching` for auditability and trajectory visibility, but READERS must ignore adaptive fields until `sampleCount >= minOutcomesForSelfTeaching`:

- `CompositeSignalDetector.resolveConfidence` already enforces this for signal calibration (entries below threshold fall back to `baseConfidence`).
- `DecisionEngine` applies the same rule to `trustWeight`: below-threshold snapshots are treated as `1.0` (uniform), so consensus reduces to the pre-calibration path.

Empty eligible-outcome sets must be short-circuited **before** any averaging — no division by zero, no `NaN` snapshots persisted.

#### 11.5.2 Model Trust Evolution — Initial Formula

For each distinct `modelId` with eligible outcomes, compute:

```
sampleFactor   = min(1.0, sampleCount / minOutcomesForSelfTeaching)
hitComponent   = 2.0 * (hitRate - 0.5)                          // [-1, +1]
pnlComponent   = clamp(averagePnlPercent / 5.0, -1.0, +1.0)     // ±5% saturation
rawDelta       = 0.7 * hitComponent + 0.3 * pnlComponent
trustWeight    = clamp(
                   1.0 + sampleFactor * rawDelta * (maxCalibrationDriftPercent / 100.0),
                   1.0 - maxCalibrationDriftPercent / 100.0,
                   1.0 + maxCalibrationDriftPercent / 100.0
                 )
```

Per-run movement from the prior snapshot is bounded by `AppConfig.maxCalibrationAdjustmentPerCycle`. All coefficients (`0.7`/`0.3` hit-vs-pnl split; `±5%` pnl saturation) are **initial** — chosen to match expected paper-trade ranges and retunable by follow-up spec without amending this section.

**Per-model correctness** is derived from `AnalysisResult.signals[].direction` at decision time compared with `DecisionOutcome.pnl` sign. `DecisionOutcome.modelOutcomes` is the preferred carrier if the reconciler populates it; Phase 3a may alternatively derive correctness at read-time by joining `analysis_results` ↔ `decision_outcomes` — this ADR does not pick between routes.

**DecisionEngine consumption — weighted consensus.** For each model's latest directional vote (`LONG` / `SHORT` / `NEUTRAL`), multiply by its `trustWeight`. Let:

```
weightedLong    = Σ trustWeight over models voting LONG
weightedShort   = Σ trustWeight over models voting SHORT
weightedNeutral = Σ trustWeight over models voting NEUTRAL
totalWeight     = weightedLong + weightedShort + weightedNeutral
```

Direction `X` triggers a trade iff `max(weightedX) / totalWeight >= AppConfig.minConsensusRatio`. Neutrals remain in the denominator — matching the unweighted semantics already at `DecisionEngineImpl` vote aggregation — so a single strong weighted vote cannot pass `2/3` when two other models abstained. Ties (`weightedLong == weightedShort`) or sub-threshold max resolve to `NoAction`. When `trustWeight = 1.0` for all models, this reduces exactly to the current unweighted behavior.

#### 11.5.3 Signal Weight Calibration

For each distinct `signalType` with eligible outcomes carrying that signal:

```
sampleFactor       = min(1.0, sampleCount / minOutcomesForSelfTeaching)
empiricalHitRate   = correctSignals / totalSignals        // over eligible outcomes
target             = baseConfidence
                     + sampleFactor * (empiricalHitRate - 0.5) * (maxCalibrationDriftPercent / 100.0)
adjustedConfidence = clamp(target, 0.0, 1.0) subject to:
  - |adjustedConfidence - prior|            <= maxCalibrationAdjustmentPerCycle  (per-run step)
  - |adjustedConfidence - baseConfidence|   <= maxCalibrationDriftPercent / 100  (absolute cap)
```

`CompositeSignalDetector` already reads `SignalCalibrationEntry` and gates by `sampleCount` — no reader change is needed.

#### 11.5.4 Worker Cadence + Interaction with OutcomeReconciliation

- `OutcomeReconciliationWorker` (shipped in Phase 2a, `abe29e0`): runs every 2 minutes, **writes facts** (`DecisionOutcome` rows).
- `SelfCalibrationWorker` (Phase 3a, new): runs **once per UTC day**, **reads settled outcomes** and **writes snapshots** (`ModelPerformanceSnapshot`, `SignalCalibrationEntry`). Idempotent — last-write-wins on re-run.
- Separation of concerns: the reconciler produces facts; calibration aggregates them. Decoupled cadences so a flapping reconciler can't thrash calibration.
- Clock: the calibration cutoff is `DecisionOutcome.closedAt` (close-time), not decision creation time — matching the reconciler's mental model and avoiding "in-flight" trades polluting learning signals.

#### 11.5.5 Embedding Lifecycle (Phase 3b+ — deferred past Phase 3a)

- Generate on outcome recording (case cards only, not every event)
- Score by outcome quality (risk-adjusted returns, not raw PnL — prevents rewarding lucky trades)
- Decay old embeddings (recent experience weighted higher)
- Prune embeddings that consistently correlated with bad decisions

#### 11.5.6 Cold-Start and Retrieval Evaluation

- **Cold-start mitigation** — Seed knowledge base with backtested decisions before paper trading phase.
- **Retrieval evaluation** — Before using retrieved context in live decisions, run offline evaluation: measure whether retrieved cases actually improve decision quality vs no-retrieval baseline. Add BM25/full-text search only if evaluation shows token-sensitive retrieval misses. **Realized in eval-only form by B.P0′ NonAction OPE** (`NonActionScoringWorker`, `a08be77`) — counterfactual scoring of rejected decisions over real forward klines; see [ADR-006](006-adaptive-exit-tuning.md) §4.5.

#### 11.5.7 Exit-Parameter Calibration (scope boundary)

Self-calibration §11.5.2–11.5.3 covers **model trust** and **signal confidence** only. It does **not** tune exit geometry (ATR multiplier, reward:risk, period, interval). Exit-parameter tuning — the freeze-now decision, the offline sweep/proposal harness, the enable/replace gate, and the reuse of this section's safety machinery — is governed by its own durable contract in **[ADR-006](006-adaptive-exit-tuning.md)**. Until that gate is met, exits stay frozen and self-teaching leaves them untouched.

---

## 12. Technology Stack

| Library | Version | Purpose |
|---------|---------|---------|
| Kotlin | 2.3.20 | Language |
| kotlinx.coroutines | 1.10.2 | Async execution, structured concurrency |
| kotlinx.serialization | 1.10.0 | JSON serialization |
| Ktor Client | 3.1.3 | HTTP client for all API integrations |
| Exposed | 1.0.0 | Kotlin SQL framework (ORM) |
| PostgreSQL + pgvector | pg17 | Relational + vector storage |
| HikariCP | 5.x | Connection pool |
| kotlinx.datetime | 0.7.1 | Date/time handling |
| Koin | 4.1.1 | Dependency injection |
| kotlin-logging + SLF4J + Logback | 8.0.01 / 2.0.17 / 1.5.32 | Structured logging |
| JUnit Jupiter | 6.0.3 | Testing |

---

## 13. Module Structure

### 13.1 Principles

- One module = one area of responsibility
- Each module exports **only its interface** (defined in `core`)
- Implementation is `internal`
- Modules assembled in `app` via Koin

### 13.2 Modules — Status

| # | Module | Exports | Status |
|---|--------|---------|--------|
| 1 | `core` | All interfaces, models, config | ✅ Implemented |
| 2 | `santiment` | `DataCollector` (via Koin) | ✅ Implemented |
| 3 | `bybit` | `DataCollector` + `TradeExecutor` | ✅ Implemented |
| 4 | `telegram` | `DataCollector` | 🔲 Planned (not built — no module; see ADR-004) |
| 5 | `ai-openai` | `AiAnalysisProvider` (gpt-5.5 + reasoning) | ✅ Implemented (Phase 2b) |
| 6 | `ai-anthropic` | `AiAnalysisProvider` (claude-opus-4-8 + extended thinking) | ✅ Implemented (Phase 2b) |
| 7 | `ai-google` | `AiAnalysisProvider` (gemini-3.1-pro-preview + thinking) | ✅ Implemented (Phase 2b) |
| 7a | `ai-common` | Canonical prompt builder, response parser, pricing catalog | ✅ Implemented (Phase 2b) |
| 8 | `ai-engine` | Analysis orchestration | ✅ Implemented (collapsed into `app` for MVP — see `AnalysisCycleWorker`) |
| 9 | `storage` | Repository implementations | ✅ Implemented |
| 10 | `strategy` | `DecisionEngine`, `RiskManager` | ✅ Implemented |
| 11 | `pipeline` | `EventBus`, orchestration | ✅ Implemented (collapsed into `app` for MVP) |
| 12 | `app` | `main()` — assembles everything | ✅ Implemented |

### 13.3 Dependency Graph

```
                          app
                           |
              +------------+------------+
              |            |            |
           pipeline     strategy    (all modules via Koin)
              |            |
        +-----+-----+     +-------+-------+
        |           |      |       |       |
    santiment    bybit   ai-engine storage
    telegram               |
        |            +-----+--------+-----+
        |            |     |        |     |
       core     ai-openai  |  ai-google   ai-common
                       ai-anthropic
```

Rule: dependencies always point down to `core`. Same-level modules don't know about each other.

---

## 14. Configuration

API keys stored as static constants in `core/config/ApiKeys.kt` (in `.gitignore`). Acceptable for MVP — migrate to environment variables or secrets manager before production.

**Credential separation:** Read-only market data credentials and execution credentials are treated as different trust zones. Execution keys never have withdrawal permissions.

```kotlin
object AppConfig {
    val TRADING_MODE = TradingMode.PAPER
    const val PORTFOLIO_INITIAL_USD = 10_000.0
    val BYBIT_MODE = BybitMode.DEMO
}
```

---

## 15. Deployment (MVP)

- **Runtime:** JVM application via `./gradlew :app:run`
- **Database:** Local PostgreSQL via Docker Compose (`pgvector/pgvector:pg17`)
- **Logging:** Logback → stdout + file rotation
- **Monitoring:** Console output + log analysis

### Treasury Note (Phase 4+)

When live trading: max 30% of total capital on exchange at any time. Profits swept periodically. Exchange distress signals trigger immediate position closure and withdrawal.

---

## 16. Development Roadmap

### Phase 1: Foundation (completed + in progress)

| Deliverable | Status |
|-------------|--------|
| Gradle multi-module, core models, interfaces | ✅ Done |
| Santiment data collector (GraphQL, 43 metrics, 6 signal rules) | ✅ Done |
| Santiment caching, circuit breaker, batching | ✅ Done |
| Bybit data collector (WebSocket + REST) | ✅ Done |
| Bybit trade executor (REST, market orders with TP+SL) | ✅ Done |
| App wiring (Koin bootstrap, EventBus, PipelineCoordinator) | ✅ Done |
| Storage layer (Exposed tables, event persistence) | ✅ Done |
| Strategy module (DecisionEngine, RiskManager, PositionSizer) | ✅ Done |

**Milestone:** System collects data from Santiment + Bybit, distributes via EventBus, persists to PostgreSQL. Strategy module ready for AI integration.

### Phase 2: AI + Decision Engine

| Deliverable | Status |
|-------------|--------|
| AI providers (OpenAI gpt-5.5, Claude claude-opus-4-8, Gemini gemini-3.1-pro-preview) | ✅ Done (Phase 2b). Each persists an `AiCallAudit` row per call. $10/day spend cap activates `AI_PROVIDERS_UNAVAILABLE` when breached; restart-safe via DB. `StubAiAnalysisProvider` removed — when all real providers fail, existing fallback gracefully blocks new trades. |
| AI orchestration + consensus | ✅ Done (orchestration in `AnalysisCycleWorker`, consensus in `DecisionEngineImpl`) |
| Decision engine + risk manager | ✅ Done |
| Paper trading execution | ✅ Done (BybitTradeExecutorImpl, demo mode) |
| Telegram collector | 🔲 Planned |

**Milestone:** System makes paper trading decisions with full risk management.

### Phase 3: Self-Teaching & RAG

| Deliverable | Status |
|-------------|--------|
| Hybrid retrieval (SQL + pgvector) | 🔲 Planned (RAG / KnowledgeRetriever still unbuilt) |
| Outcome tracking + feedback loop | ✅ Shipped + hardened (`abe29e0` foundation; C.P0′→C.P1 capture hardening `610d697`→`9bd42e2` — see ADR-003 §11.4). `AppConfig.calibrationDecisionsAfter` excludes stub-era outcomes from learning. |
| Signal weight calibration | ✅ Shipped (Phase 3a, `b240e29`) — durable contract §11.5.1 gating + §11.5.3 formula. |
| Model trust evolution | ✅ Shipped (Phase 3a, `b240e29`) — durable contract §11.5.2 + weighted-consensus semantics. |
| Backtesting framework | ✅ Shipped (eval-only): `ExitRuleBacktestRunner` (`53e1d8a`, lookahead-free ATR pre-check) + B.P0′ NonAction OPE (`a08be77`). See [ADR-006](006-adaptive-exit-tuning.md). |
| Adaptive (ATR) exits + tuning policy | ✅ Exits shipped (`53e1d8a`, enabled DEMO); tuning policy governed by [ADR-006](006-adaptive-exit-tuning.md). |

**Milestone:** System learns from past decisions and improves over time.

### Phase 4: Live Trading

- Review 30+ days paper trading performance
- If Sharpe > 1.5 and max drawdown < 10%: enable live trading with minimum capital
- Gradual capital increase

---

## 17. Risks & Mitigations

| Risk | Impact | Mitigation |
|------|--------|------------|
| API costs escalate | High | Budget alerts, model throttling, cache responses |
| AI hallucination → bad trade | High | Multi-model consensus, hard risk limits, paper trading first |
| Exchange API downtime | Medium | Graceful degradation, position guards |
| Self-teaching overfits to recent regime | High | Regime detection, embedding decay, bounded calibration |
| Cold-start: no historical experience | Medium | Seed with backtested decisions |
| Data source API changes | Medium | Abstraction layer, integration tests |
| Correlated model failure | Medium | Diverse prompting, monitor agreement rates |
| Feedback poisoning (lucky trades rewarded) | Medium | Risk-adjusted returns for scoring, not raw PnL |
| Source contamination (manipulated channels) | Medium | Multi-source verification, confidence thresholds |
| Silent data degradation | Medium | Data quality monitoring, freshness checks |
| Strategy leakage to third-party LLMs | Low | Minimize sensitive data in prompts |

---

## 18. Success Criteria

| Metric | Target | Measured After |
|--------|--------|---------------|
| Paper trading Sharpe ratio | > 1.5 | 30 days |
| Max drawdown | < 10% | 30 days |
| Win rate | > 55% | 30 days |
| System uptime | > 99% | Any 7-day window |
| Decision latency | < 30 seconds | Signal to decision |
| Self-teaching improvement | Hit rate improves month-over-month | 90 days |
| Beat BTC buy-and-hold | Required for continued development | 90 days |

---

## 19. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Which specific Telegram channels to monitor? | Open |
| 2 | Optimal analysis frequency vs API cost? | Open — calibrate in Phase 1 |
| 3 | Support futures/shorts from the start? | Open — adds complexity |
| 4 | Minimum viable capital for live trading? | Open — depends on position sizing |
| 5 | Best embedding provider for cost/quality tradeoff? | Open — evaluate in Phase 3 |
| 6 | Optimal embedding decay rate for market regime shifts? | Open — calibrate empirically |
| 7 | Optimal calibration window (30d, 90d, 180d)? | Open — start with 90d |

---

## Appendix A: Estimated Monthly Costs (MVP)

| Service | Cost |
|---------|------|
| Santiment Business Max | $399 |
| OpenAI (primary analysis, ~1M tokens/day) | ~$50-100 |
| Anthropic (critical decisions only) | ~$30-50 |
| Google AI | ~$10-20 |
| Bybit API | $0 |
| Telegram (TDLib) | $0 |
| PostgreSQL (local Docker) | $0 |
| **Total** | **~$490-570/mo** |

<!-- nudev: v1.0.21 | skill: adr | model: claude-opus-4-6 | revised 2026-06-04 by claude-opus-4-8: aligned to shipped state (Loops 6–18) + ADR-006 -->
