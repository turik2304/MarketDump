# ADR-001: System Architecture — MarketDump

**Status:** Proposed  
**Date:** 2026-02-22  
**Authors:** Artur Sibagatullin  

---

## 1. Context

### 1.1 Motivation

We want to build an automated system that mimics the decision-making process of a professional crypto investor:

1. **Collect data** from multiple sources (on-chain metrics, social signals, news, geopolitics).
2. **Analyze and interpret** data using AI/LLM models.
3. **Make trading decisions** with clear risk management.
4. **Track outcomes** and learn from past decisions.
5. **Accumulate experience** — a knowledge base of decisions, their rationale, and actual results.

The ultimate goal: **maximize returns with controlled risk**, preferring guaranteed moderate profit over high-risk high-reward scenarios.

### 1.2 Constraints

- Console application (no UI in MVP).
- Kotlin/JVM, not Android — despite the project template, we will reconfigure to a pure JVM application.
- Budget-conscious: prefer free tiers and cost-effective API plans initially.
- We work with real money, so every decision must be justified, logged, and auditable.

### 1.3 Key Questions This ADR Answers

| # | Question | Section |
|---|----------|---------|
| 1 | What data sources do we use and why? | 2 |
| 2 | How do we collect and store data? | 3 |
| 3 | How do we process and interpret data? | 4 |
| 4 | How do we make trading decisions? | 5 |
| 5 | How do we manage risk? | 6 |
| 6 | How do we track decisions and learn? | 7 |
| 7 | What is the technology stack? | 8 |
| 8 | What is the module structure? | 9 |
| 9 | What about MCP and RAG? | 10 |
| 10 | What is the deployment model? | 11 |
| 11 | What is the development roadmap? | 12 |

---

## 2. Data Sources

### 2.1 Decision

Use a **multi-source approach** to triangulate signals. No single source is reliable enough alone.

### 2.2 Primary Sources

#### 2.2.1 Santiment API (On-Chain & Social Metrics)

- **URL:** https://api.santiment.net
- **Protocol:** GraphQL (exclusively, no REST)
- **Documentation:** https://academy.santiment.net/for-developers/
- **Plan:** Business Max ($399/mo)
- **Limits:**
  - 80,000 API calls/month
  - 4,000 API calls/minute
  - Full real-time data access (no lag)
  - Full historical data (since 2009 for some metrics)
  - 2,800+ tracked crypto assets
  - 1,000+ available metrics

**Why Business Max and not cheaper plans:**

| Feature | Free | Pro ($49/mo) | Business Max ($399/mo) |
|---------|------|-------------|----------------------|
| API calls/month | 1,000 | 5,000 | **80,000** |
| API calls/minute | 10 | 100 | **4,000** |
| Real-time data | 30-day lag | 30-day lag | **No lag** |
| Historical data | 1 year | ~2 years | **Full (since 2009)** |
| Metrics access | Partial | Full | **Full** |

For our use case (automated trading), the **30-day lag on cheaper plans is a dealbreaker** — we need real-time on-chain data to detect whale movements and sentiment shifts as they happen. The 80K calls/month and 4K calls/min rate limit allows us to poll multiple metrics for multiple assets every few minutes without throttling.

**Key metric categories (1,000+ total):**

*On-Chain Metrics:*
  - `daily_active_addresses` — network activity, user engagement
  - `exchange_inflow` / `exchange_outflow` — token flow to/from exchanges (whale deposits = sell pressure)
  - `whale_transaction_count` — large holder activity (>$100K transactions)
  - `network_realized_profit_loss` — on-chain P&L realization (capitulation/euphoria signals)
  - `mvrv_ratio` — market value to realized value (historically best overbought/oversold indicator)
  - `supply_on_exchanges` — total tokens held on exchanges (sell pressure proxy)
  - `age_consumed` / `dormant_circulation` — old coins moving (smart money activity)
  - `transaction_volume` — total on-chain transfer volume
  - `nvt_ratio` — network value to transactions (P/E ratio equivalent)

*Social Metrics:*
  - `social_volume` — total mentions across platforms (Telegram, Twitter, Reddit, etc.)
  - `social_dominance` — share of total crypto social discussion
  - `sentiment_volume_consumed` — weighted sentiment score
  - `weighted_social_sentiment` — quality-adjusted social mood

*Development Metrics:*
  - `dev_activity` — GitHub activity (commits, PRs, issues)
  - `dev_activity_contributors_count` — active developer count
  - `github_activity` — raw GitHub event count

*Market Metrics:*
  - `funding_rate` — futures market sentiment (positive = longs pay shorts)
  - `open_interest` — total open futures contracts
  - `price_usd` / `volume_usd` — basic price/volume data
  - `price_usd_change_1d` / `price_usd_change_7d` — price momentum

*Holder Distribution:*
  - `amount_in_top_holders` — concentration in top wallets
  - `holders_distribution_*` — breakdown by balance ranges (0-1, 1-10, ..., 1M+ tokens)

**GraphQL query example:**

```graphql
{
  getMetric(metric: "mvrv_usd") {
    timeseriesData(
      slug: "bitcoin"
      from: "2026-02-01T00:00:00Z"
      to: "2026-02-22T00:00:00Z"
      interval: "1h"
    ) {
      datetime
      value
    }
  }
}
```

**Rationale:** Santiment is the market leader in on-chain + social analytics since 2014. The GraphQL API is flexible, well-documented, and covers 75M+ labeled ETH addresses and 65M+ BTC addresses. Business Max plan gives us the real-time, high-throughput access essential for automated trading decisions. The $399/mo cost is justified by the quality and breadth of data that would cost significantly more to replicate from multiple separate providers.

#### 2.2.2 Bybit API v5 (Market Data & Execution)

- **URL:** https://api.bybit.com
- **Documentation:** https://bybit-exchange.github.io/docs/v5/guide
- **Protocol:** REST + WebSocket
- **Cost:** Free (no paid tiers for API access)
- **Categories:** `spot`, `linear` (USDT perpetual futures), `inverse` (coin-margined futures), `option`

**REST endpoints (market data):**
  - `GET /v5/market/kline` — OHLCV candlestick data (1min to 1month)
  - `GET /v5/market/tickers` — 24h ticker stats (price, volume, change %)
  - `GET /v5/market/orderbook` — order book depth (up to 200 levels)
  - `GET /v5/market/recent-trade` — recent trades
  - `GET /v5/market/instruments-info` — trading pairs info (min qty, tick size, etc.)

**WebSocket streams (real-time, no rate limits on public streams):**
  - `publicTrade.{symbol}` — tick-by-tick trade feed
  - `orderbook.{depth}.{symbol}` — live order book (1/50/200 levels, push frequency 10ms-100ms)
  - `kline.{interval}.{symbol}` — live candlestick updates (confirmed + in-progress candles)
  - `tickers.{symbol}` — 24h rolling ticker updates

**REST endpoints (trading):**
  - `POST /v5/order/create` — place order (market, limit, conditional)
  - `POST /v5/order/amend` — modify open order
  - `POST /v5/order/cancel` — cancel order
  - `GET /v5/order/realtime` — open orders
  - `GET /v5/position/list` — current positions (futures)
  - `GET /v5/account/wallet-balance` — portfolio balance

**WebSocket streams (private, account):**
  - `order` — real-time order status updates
  - `execution` — fill notifications
  - `position` — position changes
  - `wallet` — balance updates

**Rate limits:**
  - REST: varies per endpoint (10-120 req/s depending on endpoint)
  - WebSocket public: up to 1,000 connections per IP
  - WebSocket private: max 500 connections per 5 min window

**Why Bybit over Binance:**
- Bybit v5 API is more modern and unified (single API for spot + derivatives)
- Better WebSocket architecture — public streams have no rate limits
- Strong derivatives market (perpetual futures) — important for short positions
- Demo environment available for paper trading (`api-demo.bybit.com`)
- Good liquidity across major pairs
- More crypto-friendly regulatory posture

**Rationale:** Bybit serves two essential roles that Santiment cannot: (1) **real-time price data** via WebSocket at tick-level granularity for precise entry/exit timing, and (2) **trade execution** — placing and managing actual orders. The free API with generous limits makes it ideal for automated trading.

### 2.3 News & Geopolitical Sources

#### 2.3.1 Telegram Channels

- **Approach:** TDLib (Telegram Client API) via a dedicated Telegram account
- **How:** Use `searchPublicChat` → `joinChat` → `getChatHistory` and subscribe to `updateNewMessage`
- **Target channels:** curated list of crypto news, geopolitics, macroeconomics, and whale-alert channels
- **Data:** text messages and captions attached to media posts
- **Limitations:** Requires manual channel curation and careful rate limiting to avoid Telegram anti-abuse restrictions

**Rationale:** Telegram is the primary communication platform for crypto communities. Many breaking news and alpha signals appear here first.

### 2.4 Excluded: Twitter/X API

**Decision:** Not included in MVP (Phase 1-3).

**Reasons:**
- Santiment Business Max already aggregates Twitter data in `social_volume_total` and `weighted_sentiment_total` (ML model trained on 1.6M+ tweets)
- Twitter/X API pricing is prohibitive: Basic $200/mo for 15K reads, pay-per-use $0.005/read (~$720/mo for meaningful monitoring)
- Telegram channels repost key tweets with 1-5 min delay — acceptable for medium-term strategy
- May be reconsidered in Phase 4 if signal gaps are identified

### 2.5 Source Priority Matrix

| Source | Data Type | Latency | Cost | Reliability | Priority |
|--------|-----------|---------|------|-------------|----------|
| Bybit WS | Price, volume, trades, order book | Real-time | Free | High | P0 |
| Santiment (Business Max) | On-chain, social, dev metrics | **Real-time** | $399/mo | High | P0 |
| Telegram (TDLib) | News, whale alerts, sentiment | Near real-time | Free | Medium | P1 |

---

## 3. Data Collection & Storage

### 3.1 Decision

Use a **pipeline architecture** with dedicated collectors per source, a unified event bus, and persistent storage.

### 3.2 Collection Architecture

```
[Santiment Collector] ---|
[Bybit Collector]    ---|---> [Event Bus (Channel)] ---> [Storage Engine]
[Telegram Collector] ---|                            |
                                                     +--> [Analysis Engine]
```

Each collector implements the `DataCollector` interface:

```kotlin
// core/src/.../api/DataCollector.kt — PUBLIC interface
interface DataCollector {
    val source: DataSource
    suspend fun start()
    suspend fun stop()
    fun events(): SharedFlow<MarketEvent>
}
```

**Contract:**
- Runs in its own coroutine scope
- Has independent retry/backoff logic
- Normalizes all data into a unified `MarketEvent` format
- Emits events via `SharedFlow` (subscribers: storage, analysis engine, risk manager)

### 3.3 Data Model — `MarketEvent`

```kotlin
@Serializable
sealed interface MarketEvent {
    val id: String
    val timestamp: Instant
    val source: DataSource

    @Serializable
    data class PriceUpdate(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val price: Double,
        val volume24h: Double,
        val changePercent24h: Double
    ) : MarketEvent

    @Serializable
    data class OnChainMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val metricName: String,
        val value: Double,
        val metadata: Map<String, String> = emptyMap()
    ) : MarketEvent

    @Serializable
    data class NewsSignal(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val title: String,
        val content: String,
        val sentiment: Sentiment? = null,
        val relevanceScore: Double? = null,
        val tags: List<String> = emptyList()
    ) : MarketEvent

    @Serializable
    data class SocialMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val platform: String,
        val volume: Long,
        val sentiment: Sentiment? = null
    ) : MarketEvent

    @Serializable
    data class CandleUpdate(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val interval: String,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double,
        val confirmed: Boolean          // true = candle is closed and final
    ) : MarketEvent

    @Serializable
    data class LiquidationEvent(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val side: String,               // "Buy" (shorts liquidated) or "Sell" (longs liquidated)
        val size: Double,
        val price: Double
    ) : MarketEvent

    @Serializable
    data class DerivativeMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val fundingRate: Double,
        val openInterest: Double,
        val openInterestValue: Double
    ) : MarketEvent
}
```

### 3.4 Storage

**Decision:** PostgreSQL + pgvector extension

**Rationale:**
- **PostgreSQL** — robust, proven for financial data; supports ACID transactions
- **pgvector** — enables vector similarity search for RAG without a separate vector DB
- **Exposed 1.0** (JetBrains ORM) — Kotlin-native, DSL-based, type-safe

**Tables:**
| Table | Purpose |
|-------|---------|
| `market_events` | Raw normalized events from all sources |
| `price_snapshots` | OHLCV candle data for backtesting |
| `analysis_results` | AI model interpretations |
| `decisions` | Trading decisions with rationale |
| `decision_outcomes` | Actual P&L results of decisions |
| `embeddings` | Vector embeddings for RAG |
| `model_performance` | Accuracy tracking per AI model |

### 3.5 Data Retention

| Data Type | Hot Storage (SSD) | Cold Storage (Archive) |
|-----------|-------------------|------------------------|
| Price data | 90 days | Indefinite |
| On-chain metrics | 90 days | Indefinite |
| News/social | 30 days | 1 year |
| Decisions | Indefinite | — |
| Embeddings | Indefinite | — |

---

## 4. Data Processing & Interpretation (AI Engine)

### 4.1 Decision

Use a **multi-model architecture** behind a unified interface. Run multiple LLMs in parallel, compare their outputs, and aggregate results.

### 4.2 Architecture

```
                    +--> [OpenAI GPT-5.2]     --+
                    |                            |
[MarketEvent] ---> [AI Router] --+--> [Claude Opus 4.6]  --+--> [Aggregator] ---> [AnalysisResult]
                    |                            |
                    +--> [Gemini 2.5 Pro] --+
```

### 4.3 AI Provider Interface

```kotlin
// core/src/.../api/AiAnalysisProvider.kt — PUBLIC interface
interface AiAnalysisProvider {
    val name: String
    val modelId: String

    suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult
    suspend fun assessRisk(decision: ProposedDecision): RiskAssessment
}

// core/src/.../api/EmbeddingProvider.kt — separate interface for RAG
interface EmbeddingProvider {
    suspend fun generateEmbedding(text: String): FloatArray
}
```

Each AI module (`ai-openai`, `ai-claude`, `ai-gemini`) implements `AiAnalysisProvider`. `EmbeddingProvider` implemented only by `ai-openai` (using `text-embedding-3-large`). `ai-engine` orchestrates all providers and manages RAG.

### 4.4 Available Models

| Provider | Model | Input Cost (1M tokens) | Output Cost (1M tokens) | Strengths |
|----------|-------|------------------------|-------------------------|-----------|
| OpenAI | GPT-5.2 | $1.75 | $14.00 | Fast, structured output |
| Anthropic | Claude Opus 4.6 | ~$15.00 | ~$75.00 | Deep reasoning, 1M context window |
| Google | Gemini 2.5 Pro | $1.25-$2.50 | $5.00-$10.00 | Cost-effective, good multimodal |

**Strategy:**
- **GPT-5.2** — primary workhorse for frequent analysis (cost-effective)
- **Claude Opus 4.6** — for deep analysis on critical decisions (best reasoning)
- **Gemini 2.5 Pro** — backup + comparison baseline

### 4.5 Analysis Types

| Analysis Type | Frequency | Trigger | Models Used |
|---------------|-----------|---------|-------------|
| Market Overview | Every 4 hours | Timer | GPT-5.2 |
| Signal Detection | On each MarketEvent batch | Event | GPT-5.2 |
| Deep Analysis | On significant signal | Signal threshold | All 3 models |
| Risk Assessment | Before each trade decision | Decision pipeline | Claude Opus 4.6 + GPT-5.2 |
| News Interpretation | On each news event | Event | GPT-5.2 + Gemini |
| Portfolio Review | Daily | Timer | Claude Opus 4.6 |

### 4.6 Prompt Engineering Strategy

Each analysis type has:
1. **System prompt** — role definition, constraints, output format
2. **Context window** — relevant historical data, current portfolio, recent decisions
3. **Output schema** — strictly typed JSON (validated via kotlinx.serialization)
4. **Chain-of-thought** — require reasoning before conclusion

Example structured output:

```kotlin
@Serializable
data class AnalysisResult(
    val provider: String,
    val timestamp: Instant,
    val marketSentiment: Sentiment,       // BULLISH, BEARISH, NEUTRAL
    val confidenceScore: Double,          // 0.0 - 1.0
    val keyInsights: List<String>,
    val signals: List<TradingSignal>,
    val reasoning: String,                // chain-of-thought
    val riskFactors: List<String>,
    val timeHorizon: TimeHorizon          // SHORT (hours), MEDIUM (days), LONG (weeks)
)
```

---

## 5. Decision Engine

### 5.1 Decision

Implement a **multi-stage decision pipeline** with mandatory consensus and risk gates.

### 5.2 Pipeline

```
[Analysis Results] ---> [Signal Aggregator] ---> [Consensus Check]
                                                       |
                                              (>=2/3 models agree?)
                                                       |
                                                  YES  |  NO ---> [Log & Skip]
                                                       v
                                              [Risk Assessment]
                                                       |
                                              (risk <= threshold?)
                                                       |
                                                  YES  |  NO ---> [Log & Skip]
                                                       v
                                              [Position Sizer]
                                                       |
                                                       v
                                              [Decision Record]
                                                       |
                                                       v
                                              [Execution / Paper Trade]
```

### 5.3 Consensus Rules

- **Strong signal:** >= 3/3 models agree on direction with confidence > 0.7 each
- **Moderate signal:** >= 2/3 models agree with average confidence > 0.6
- **Weak/No signal:** anything else -> no trade

### 5.4 Decision Types

```kotlin
@Serializable
sealed interface TradingDecision {
    val id: String
    val timestamp: Instant
    val symbol: String
    val rationale: String
    val consensusScore: Double
    val riskScore: Double

    @Serializable
    data class OpenLong(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        val entryPrice: Double,
        val targetPrice: Double,
        val stopLossPrice: Double,
        val positionSizePercent: Double,   // % of portfolio
        val timeHorizon: TimeHorizon
    ) : TradingDecision

    @Serializable
    data class CloseLong(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        val exitPrice: Double,
        val originalDecisionId: String
    ) : TradingDecision

    @Serializable
    data class Hold(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        val reviewAt: Instant
    ) : TradingDecision

    // OpenShort, CloseShort for futures
}
```

### 5.5 Decision Frequency

| Time Horizon | Check Frequency | Position Duration |
|-------------|-----------------|-------------------|
| Scalp | Every 5 min | Minutes to 1 hour |
| Short | Every 1 hour | 1-24 hours |
| Medium | Every 4 hours | 1-7 days |
| Long | Daily | 1-4 weeks |

**Initial focus:** Medium term (4h checks, 1-7 day positions) — best balance of signal quality and cost.

---

## 6. Risk Management

### 6.1 Decision

Implement **conservative, rule-based risk management** that cannot be overridden by AI.

### 6.2 Hard Rules (Non-Negotiable)

| Rule | Value | Description |
|------|-------|-------------|
| Max position size | 5% of portfolio | No single position > 5% |
| Max total exposure | 30% of portfolio | Total in positions <= 30% |
| Max daily loss | 3% of portfolio | Stop all trading for 24h if hit |
| Max weekly loss | 7% of portfolio | Stop all trading for 1 week if hit |
| Stop-loss | Always required | Every position must have a stop-loss |
| Max risk per trade | 1% of portfolio | Maximum loss on any single trade |
| Min consensus | 2/3 models | At least 2 out of 3 models must agree |
| Min confidence | 0.6 average | Average confidence across agreeing models |
| Cooldown period | 1 hour | Between same-symbol decisions |

### 6.3 Position Sizing (Kelly Criterion, Conservative)

```
Position Size = (Portfolio * Max Risk Per Trade) / (Entry Price - Stop Loss Price)
```

Then capped by: `min(calculatedSize, portfolio * maxPositionSize)`

### 6.4 Dynamic Risk Adjustment

- **High volatility** (ATR > 2x average): reduce max position size to 3%
- **Correlation risk**: if > 3 positions in same sector, reduce exposure
- **Drawdown escalation**: progressive reduction after consecutive losses

### 6.5 Paper Trading Phase

**Mandatory:** The system MUST run in paper trading mode for at least **30 days** before any real money is used. During this phase:
- All decisions are logged as if real
- P&L is tracked virtually
- Model performance is benchmarked
- Risk parameters are validated

---

## 7. Learning & Experience System

### 7.1 Decision

Build a **feedback loop** that tracks every decision's outcome and uses it to improve future decisions via RAG.

### 7.2 Decision Lifecycle

```
[Decision Made] ---> [Executed/Paper Traded] ---> [Outcome Tracked]
       |                                                |
       v                                                v
  [Stored in DB]                              [P&L Calculated]
       |                                                |
       v                                                v
  [Embedded (vector)]                         [Model Accuracy Updated]
       |                                                |
       +----------- [RAG Knowledge Base] <--------------+
```

### 7.3 What We Track Per Decision

```kotlin
@Serializable
data class DecisionOutcome(
    val decisionId: String,
    val entryPrice: Double,
    val exitPrice: Double,
    val pnlAbsolute: Double,
    val pnlPercent: Double,
    val duration: Duration,
    val maxDrawdown: Double,
    val maxProfit: Double,
    val exitReason: ExitReason,       // STOP_LOSS, TAKE_PROFIT, MANUAL, TIMEOUT, SIGNAL_REVERSAL
    val marketConditions: String,     // AI-generated summary of market at decision time
    val modelPerformance: Map<String, Boolean>  // which models were right
)
```

### 7.4 RAG Implementation

**How it works:**
1. Every decision + outcome pair is embedded into a vector using `text-embedding-3-large` (OpenAI) or model-specific embeddings
2. Stored in PostgreSQL pgvector
3. Before making a new decision, the system retrieves the K most similar past decisions
4. These are injected into the LLM context as "experience"

**Query example:**
> "Given BTC showing rising MVRV with declining exchange inflow and social volume spike, retrieve similar past scenarios"

This gives the AI "institutional memory" — it learns what worked and what didn't.

### 7.5 Model Performance Tracking

| Metric | Description |
|--------|-------------|
| Hit rate | % of decisions that were profitable |
| Average P&L | Mean return per decision |
| Sharpe ratio | Risk-adjusted return |
| Max drawdown | Worst peak-to-trough |
| By-model accuracy | Which model predicted correctly most often |
| By-signal accuracy | Which signal types are most reliable |
| By-timeframe accuracy | Which time horizons work best |

Over time, we can adjust model weights and trust scores based on this data.

---

## 8. Technology Stack

### 8.1 Decision

Pure Kotlin/JVM with coroutines-first architecture. No Android dependencies.

### 8.2 Core Dependencies

| Library | Version | Purpose |
|---------|---------|---------|
| Kotlin | 2.3.0 | Language |
| kotlinx.coroutines | 1.10.1 | Async execution, structured concurrency |
| kotlinx.serialization | 1.10.0 | JSON serialization/deserialization |
| Ktor Client | 3.4.0 | HTTP client for all API integrations |
| Ktor Client CIO | 3.4.0 | Coroutine-based HTTP engine |
| Ktor Client Content Negotiation | 3.4.0 | Automatic JSON serialization |
| Ktor Client WebSockets | 3.4.0 | Bybit real-time feeds |
| Exposed | 1.0.0 | Kotlin SQL framework (ORM) |
| PostgreSQL JDBC | 42.7.x | Database driver |
| HikariCP | 5.x | Connection pool |
| kotlinx.datetime | 0.6.x | Date/time handling |
| Koin | 4.x | Dependency injection |
| kotlin-logging + SLF4J + Logback | latest | Structured logging |

### 8.3 Build System

- **Gradle** with Kotlin DSL
- **Version Catalog** (`libs.versions.toml`)
- Multi-module project

### 8.4 Why These Choices

| Choice | Why | Alternatives Considered |
|--------|-----|------------------------|
| Ktor (not Retrofit) | Multiplatform, coroutines-native, WebSocket support | Retrofit — Android-centric, no native WS |
| Exposed (not Hibernate) | Kotlin-native, DSL, lightweight, JetBrains backed | Hibernate — heavy, XML-centric |
| PostgreSQL + pgvector | One DB for both relational + vector data | Separate vector DB (Qdrant/Milvus) — operational complexity |
| Koin (not Dagger) | Lightweight, no code generation, Kotlin-first | Dagger/Hilt — Android-focused, annotation heavy |
| Console app (not server) | MVP simplicity, no HTTP overhead | Ktor Server — premature for Phase 1 |

---

## 9. Module Structure

### 9.1 Decision

**Every system component is a separate Gradle module.** Only the API interface (interface / abstract class) is exposed. Implementation is hidden. Modules communicate only through interfaces defined in `core`.

**Principles:**
- One module = one area of responsibility
- Each module exports **only the interface** (API surface)
- Implementation is `internal`, not visible to other modules
- Configuration via `core:config` — static keys (hardcoded constants)
- Modules are assembled in `app` via DI (Koin)

### 9.2 Modules

```
MarketDump/
│
├── core/                              # Shared contracts, models, config
│   └── src/main/kotlin/com/marketdump/core/
│       ├── model/
│       │   ├── MarketEvent.kt                # sealed interface — unified event model
│       │   ├── TradingDecision.kt            # sealed interface — decision types
│       │   ├── AnalysisResult.kt             # AI analysis output model
│       │   └── Enums.kt                      # Sentiment, TimeHorizon, Priority, etc.
│       ├── config/
│       │   └── ApiKeys.kt                    # object ApiKeys — hardcoded static keys
│       ├── api/                              # PUBLIC interfaces for all modules
│       │   ├── DataCollector.kt              # interface DataCollector
│       │   ├── AiAnalysisProvider.kt         # interface AiAnalysisProvider
│       │   ├── TradeExecutor.kt              # interface TradeExecutor
│       │   ├── RiskManager.kt                # interface RiskManager
│       │   ├── DecisionEngine.kt             # interface DecisionEngine
│       │   ├── EventBus.kt                   # interface EventBus
│       │   └── Repository.kt                 # interfaces for storage
│       └── util/
│           └── Extensions.kt                 # shared extension functions
│
├── santiment/                         # Santiment data collector
│   └── src/main/kotlin/com/marketdump/santiment/
│       ├── SantimentCollectorImpl.kt         # internal class, implements DataCollector
│       ├── SantimentGraphQlClient.kt         # internal — GraphQL HTTP client
│       ├── SantimentMetricParser.kt          # internal — response parsing
│       ├── SantimentSignalDetector.kt        # internal — composite signal logic
│       └── di/
│           └── SantimentModule.kt            # Koin module: binds interface → impl
│
├── bybit/                             # Bybit market data + execution
│   └── src/main/kotlin/com/marketdump/bybit/
│       ├── BybitCollectorImpl.kt             # internal, implements DataCollector
│       ├── BybitExecutorImpl.kt              # internal, implements TradeExecutor
│       ├── rest/
│       │   ├── BybitRestClient.kt            # internal — REST API client
│       │   ├── BybitAuth.kt                  # internal — HMAC-SHA256 signing
│       │   └── BybitOrderManager.kt          # internal — order CRUD
│       ├── ws/
│       │   ├── BybitWebSocketClient.kt       # internal — WS connection manager
│       │   ├── BybitPublicStream.kt          # internal — public topics handler
│       │   └── BybitPrivateStream.kt         # internal — private topics handler
│       ├── model/
│       │   ├── BybitResponses.kt             # internal — REST response DTOs
│       │   ├── BybitWsMessages.kt            # internal — WS message DTOs
│       │   └── InstrumentSpec.kt             # internal — trading pair specs
│       └── di/
│           └── BybitModule.kt                # Koin module
│
├── telegram/                          # Telegram channel monitoring
│   └── src/main/kotlin/com/marketdump/telegram/
│       ├── TelegramCollectorImpl.kt          # internal, implements DataCollector
│       ├── TdLibClient.kt                    # internal — TDLib wrapper
│       ├── ChannelManager.kt                 # internal — join/monitor channels
│       ├── MessageParser.kt                  # internal — text + entity extraction
│       ├── WhaleAlertParser.kt               # internal — structured whale alert parsing
│       ├── ChannelRegistry.kt                # internal — channel config + quality metrics
│       └── di/
│           └── TelegramModule.kt             # Koin module
│
├── ai-openai/                         # OpenAI GPT provider
│   └── src/main/kotlin/com/marketdump/ai/openai/
│       ├── OpenAiProviderImpl.kt             # internal, implements AiAnalysisProvider
│       ├── OpenAiHttpClient.kt               # internal — Ktor client for OpenAI API
│       ├── OpenAiPromptFormatter.kt          # internal — prompt templates
│       └── di/
│           └── OpenAiModule.kt               # Koin module
│
├── ai-claude/                         # Anthropic Claude provider
│   └── src/main/kotlin/com/marketdump/ai/claude/
│       ├── ClaudeProviderImpl.kt             # internal, implements AiAnalysisProvider
│       ├── ClaudeHttpClient.kt               # internal — Ktor client for Anthropic API
│       ├── ClaudePromptFormatter.kt          # internal — prompt templates
│       └── di/
│           └── ClaudeModule.kt               # Koin module
│
├── ai-gemini/                         # Google Gemini provider
│   └── src/main/kotlin/com/marketdump/ai/gemini/
│       ├── GeminiProviderImpl.kt             # internal, implements AiAnalysisProvider
│       ├── GeminiHttpClient.kt               # internal — Ktor client for Google AI API
│       ├── GeminiPromptFormatter.kt          # internal — prompt templates
│       └── di/
│           └── GeminiModule.kt               # Koin module
│
├── ai-engine/                         # AI orchestration: multi-model, RAG, aggregation
│   └── src/main/kotlin/com/marketdump/ai/engine/
│       ├── AnalysisEngineImpl.kt             # internal — runs all providers in parallel
│       ├── ResultAggregator.kt               # internal — consensus from multiple models
│       ├── PromptBuilder.kt                  # internal — context assembly for prompts
│       ├── rag/
│       │   ├── RagEngine.kt                  # internal — retrieval-augmented generation
│       │   ├── EmbeddingService.kt           # internal — vector embedding generation
│       │   └── SimilaritySearch.kt           # internal — pgvector similarity queries
│       └── di/
│           └── AiEngineModule.kt             # Koin module
│
├── storage/                           # PostgreSQL + pgvector persistence
│   └── src/main/kotlin/com/marketdump/storage/
│       ├── DatabaseFactory.kt                # internal — connection pool, migrations
│       ├── tables/
│       │   ├── MarketEventsTable.kt          # internal — Exposed table definitions
│       │   ├── DecisionsTable.kt
│       │   ├── EmbeddingsTable.kt
│       │   ├── ModelPerformanceTable.kt
│       │   └── TelegramMessagesTable.kt
│       ├── repository/
│       │   ├── EventRepositoryImpl.kt        # internal, implements Repository interfaces
│       │   ├── DecisionRepositoryImpl.kt
│       │   └── EmbeddingRepositoryImpl.kt
│       └── di/
│           └── StorageModule.kt              # Koin module
│
├── strategy/                          # Decision engine, risk, execution orchestration
│   └── src/main/kotlin/com/marketdump/strategy/
│       ├── DecisionEngineImpl.kt             # internal, implements DecisionEngine
│       ├── ConsensusChecker.kt               # internal — multi-model consensus logic
│       ├── PositionSizer.kt                  # internal — Kelly criterion, position calc
│       ├── risk/
│       │   ├── RiskManagerImpl.kt            # internal, implements RiskManager
│       │   ├── RiskRules.kt                  # internal — hard rules (max position, etc.)
│       │   └── DrawdownTracker.kt            # internal — portfolio drawdown monitoring
│       ├── execution/
│       │   ├── PaperTradeExecutor.kt         # internal, implements TradeExecutor
│       │   └── LiveTradeExecutor.kt          # internal, delegates to BybitExecutor
│       ├── learning/
│       │   ├── OutcomeTracker.kt             # internal — decision outcome recording
│       │   └── PerformanceAnalyzer.kt        # internal — model accuracy stats
│       └── di/
│           └── StrategyModule.kt             # Koin module
│
├── pipeline/                          # Event bus, orchestration flow
│   └── src/main/kotlin/com/marketdump/pipeline/
│       ├── EventBusImpl.kt                   # internal, implements EventBus
│       ├── CollectorOrchestrator.kt          # internal — starts/stops all collectors
│       ├── AnalysisPipeline.kt               # internal — event → analysis → decision flow
│       └── di/
│           └── PipelineModule.kt             # Koin module
│
├── app/                               # Entry point, DI assembly, CLI
│   └── src/main/kotlin/com/marketdump/
│       ├── Application.kt                    # main() — assembles all Koin modules, starts
│       └── cli/
│           └── CommandHandler.kt             # console commands (status, force-analyze, etc.)
│
├── docs/
│   └── adr/
│       ├── 001-system-architecture.md
│       ├── 002-santiment-integration.md
│       ├── 003-bybit-integration.md
│       └── 004-telegram-integration.md
│
├── gradle/
│   └── libs.versions.toml
├── build.gradle.kts
└── settings.gradle.kts
```

**Total: 13 Gradle modules**

| # | Module | Exports (public API) | Depends on |
|---|--------|--------------------------|-----------|
| 1 | `core` | All interfaces, models, config | — (none) |
| 2 | `santiment` | `DataCollector` (via Koin) | `core` |
| 3 | `bybit` | `DataCollector` + `TradeExecutor` (via Koin) | `core` |
| 4 | `telegram` | `DataCollector` (via Koin) | `core` |
| 5 | `ai-openai` | `AiAnalysisProvider` (via Koin) | `core` |
| 6 | `ai-claude` | `AiAnalysisProvider` (via Koin) | `core` |
| 7 | `ai-gemini` | `AiAnalysisProvider` (via Koin) | `core` |
| 8 | `ai-engine` | Analysis orchestration (via Koin) | `core`, `storage` |
| 9 | `storage` | Repository implementations (via Koin) | `core` |
| 10 | `strategy` | `DecisionEngine`, `RiskManager` (via Koin) | `core`, `storage` |
| 11 | `pipeline` | `EventBus`, orchestration (via Koin) | `core` |
| 12 | `app` | `main()` — assembles everything | All modules |

### 9.3 Module Dependency Graph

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
        |            +-----+-----+
        |            |     |     |
       core     ai-openai  |  ai-gemini
                       ai-claude
```

**Rule:** Dependency arrows **always point down to `core`**. Modules at the same level **do not know about each other**. `santiment` doesn't know about `bybit`. `ai-openai` doesn't know about `ai-claude`. Communication is only through interfaces from `core` and the DI container (Koin) in `app`.

### 9.4 Interface Boundary — Examples

**Each module exposes ONLY the interface from `core`:**

```kotlin
// core/src/.../api/DataCollector.kt — PUBLIC interface
interface DataCollector {
    val source: DataSource
    suspend fun start()
    suspend fun stop()
    fun events(): SharedFlow<MarketEvent>
}

// santiment/src/.../SantimentCollectorImpl.kt — INTERNAL implementation
internal class SantimentCollectorImpl(
    private val client: SantimentGraphQlClient,
    private val signalDetector: SantimentSignalDetector
) : DataCollector {
    override val source = DataSource.SANTIMENT
    override suspend fun start() { /* ... */ }
    override suspend fun stop() { /* ... */ }
    override fun events(): SharedFlow<MarketEvent> = _events.asSharedFlow()
}

// santiment/src/.../di/SantimentModule.kt — Koin binding
val santimentModule = module {
    single<DataCollector>(named("santiment")) {
        SantimentCollectorImpl(get(), get())
    }
}
```

**`app` assembles all modules:**

```kotlin
// app/src/.../Application.kt
fun main() {
    startKoin {
        modules(
            santimentModule,
            bybitModule,
            telegramModule,
            openAiModule,
            claudeModule,
            geminiModule,
            aiEngineModule,
            storageModule,
            strategyModule,
            pipelineModule
        )
    }
    // ...
}
```

---

## 10. MCP & RAG Strategy

### 10.1 MCP (Model Context Protocol)

**Assessment:** MCP is becoming a standard for AI-tool integration. Relevant existing MCP servers:

| MCP Server | Purpose | Usefulness |
|------------|---------|------------|
| CoinAPI MCP | Market data via MCP | Medium — we already have direct APIs |
| Alpaca MCP | Trading via natural language | Low — we want programmatic control |
| Hummingbot MCP | Trading bot control | Medium — interesting for execution |

**Decision:** **Build our own MCP server in Phase 2.** 

**Rationale:**
- Phase 1: Direct API integration is simpler and gives us full control
- Phase 2: Expose our system as an MCP server so external AI agents (Claude, GPT) can query our analysis, decision history, and market data
- This makes MarketDump a "tool" that any AI agent can use

### 10.2 RAG (Retrieval-Augmented Generation)

**Decision:** Implement RAG using PostgreSQL + pgvector.

**Architecture:**
1. **Embedding generation** — use OpenAI `text-embedding-3-large` (3072 dimensions)
2. **Storage** — pgvector column in PostgreSQL
3. **Retrieval** — cosine similarity search on decision+outcome pairs
4. **Injection** — top-K results added to LLM context window

**What gets embedded:**
- Decision rationale + outcome summary (concatenated text)
- News articles that led to significant market moves
- Analysis results that preceded successful trades

**Why not a dedicated vector DB:**
- pgvector is sufficient for our scale (< 1M vectors initially)
- One less service to manage
- Transactional consistency with relational data

---

## 11. Deployment & Operations

### 11.1 Phase 1 (MVP)

- **Runtime:** JVM application launched via CLI (`./gradlew :app:run`)
- **Database:** Local PostgreSQL (Docker Compose)
- **Configuration:** `.env` / `application.conf` for non-secret runtime config; `core/config/ApiKeys.kt` for secrets during MVP
- **Logging:** Logback -> stdout + file rotation
- **Monitoring:** Console output + log analysis

### 11.2 Docker Compose Setup

```yaml
services:
  postgres:
    image: pgvector/pgvector:pg17
    environment:
      POSTGRES_DB: marketdump
      POSTGRES_USER: marketdump
      POSTGRES_PASSWORD: ${DB_PASSWORD}
    ports:
      - "5432:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data

  marketdump:
    build: .
    depends_on:
      - postgres
    restart: unless-stopped

volumes:
  pgdata:
```

### 11.3 Configuration

**Decision:** API keys are stored as **hardcoded static constants** in `core/config/ApiKeys.kt`. At this stage, this is the simplest approach that does not require secrets management infrastructure. The file is added to `.gitignore`.

```kotlin
// core/src/main/kotlin/com/marketdump/core/config/ApiKeys.kt
package com.marketdump.core.config

/**
 * Static API keys. This file MUST be in .gitignore.
 * TODO: migrate to environment variables or secrets manager before production.
 */
object ApiKeys {
    // Santiment (Business Max)
    const val SANTIMENT_API_KEY = "xxx"

    // Bybit
    const val BYBIT_API_KEY = "xxx"
    const val BYBIT_SECRET_KEY = "xxx"

    // OpenAI
    const val OPENAI_API_KEY = "xxx"

    // Anthropic
    const val ANTHROPIC_API_KEY = "xxx"

    // Google AI
    const val GOOGLE_AI_API_KEY = "xxx"

    // Telegram (TDLib)
    const val TELEGRAM_API_ID = 12345678
    const val TELEGRAM_API_HASH = "xxx"
    const val TELEGRAM_PHONE_NUMBER = "+79001234567"

    // PostgreSQL
    const val DB_HOST = "localhost"
    const val DB_PORT = 5432
    const val DB_NAME = "marketdump"
    const val DB_USER = "marketdump"
    const val DB_PASSWORD = "xxx"
}

/**
 * Application-level config constants.
 */
object AppConfig {
    /**
     * Operating modes are intentionally separate:
     * - `TRADING_MODE` controls whether the system only simulates decisions (`PAPER`)
     *   or actually executes them (`LIVE`).
     * - `BYBIT_MODE` controls which Bybit environment is used (`DEMO` or `PRODUCTION`).
     *
     * Typical progression:
     * - Phase 1-3: `TRADING_MODE = PAPER`, `BYBIT_MODE = DEMO`
     * - Phase 4: `TRADING_MODE = LIVE`, `BYBIT_MODE = PRODUCTION`
     */
    // Trading mode: PAPER or LIVE
    val TRADING_MODE = TradingMode.PAPER

    // Starting capital for paper trading (USD)
    const val PORTFOLIO_INITIAL_USD = 10_000.0

    // Bybit environment
    val BYBIT_MODE = BybitMode.DEMO   // DEMO or PRODUCTION

    enum class TradingMode { PAPER, LIVE }
    enum class BybitMode {
        DEMO,       // api-demo.bybit.com
        PRODUCTION  // api.bybit.com
    }
}
```

**`.gitignore` should contain:**
```
core/src/main/kotlin/com/marketdump/core/config/ApiKeys.kt
```

**Example usage in modules:**
```kotlin
// santiment/src/.../SantimentGraphQlClient.kt
internal class SantimentGraphQlClient(private val httpClient: HttpClient) {
    suspend fun query(graphql: String): JsonElement {
        return httpClient.post("https://api.santiment.net/graphql") {
            header("Authorization", "Apikey ${ApiKeys.SANTIMENT_API_KEY}")
            // ...
        }
    }
}
```

---

## 12. Development Roadmap

### Phase 1: Foundation (Weeks 1-4)

| Week | Deliverables |
|------|-------------|
| 1 | Project setup: Gradle multi-module, DB schema, core models, basic CI |
| 2 | Data collectors: Bybit (WebSocket + REST) |
| 3 | AI integration: OpenAI provider, basic market analysis, prompt templates |
| 4 | Storage: Exposed tables, event persistence, decision logging |

**Milestone:** System collects data and produces AI-generated market analysis to console.

### Phase 2: Decision Engine (Weeks 5-8)

| Week | Deliverables |
|------|-------------|
| 5 | Multi-model AI: Claude + Gemini providers, result aggregation |
| 6 | Decision engine: consensus checker, position sizer, risk rules |
| 7 | Paper trading: execution simulator, P&L tracking |
| 8 | Santiment integration, Telegram bot collector |

**Milestone:** System makes paper trading decisions with full risk management.

### Phase 3: Learning & RAG (Weeks 9-12)

| Week | Deliverables |
|------|-------------|
| 9 | RAG: embedding generation, pgvector integration, similarity search |
| 10 | Learning loop: outcome tracking, model performance analysis |
| 11 | Dynamic model weighting, improved prompts based on learnings |
| 12 | Back-testing framework, strategy optimization |

**Milestone:** System learns from past decisions and improves over time.

### Phase 4: Live Trading (Week 13+)

- Review 30+ days of paper trading performance
- If Sharpe ratio > 1.5 and max drawdown < 10%:
  - Enable live trading with minimum capital
  - Gradual capital increase as confidence grows
- MCP server to expose system to external AI agents

---

## 13. Risks & Mitigations

| Risk | Impact | Probability | Mitigation |
|------|--------|-------------|------------|
| API costs escalate | High | Medium | Budget alerts, model usage throttling, cache responses |
| AI hallucination leads to bad trade | High | Medium | Multi-model consensus, hard risk limits, paper trading first |
| Exchange API downtime | Medium | Low | Graceful degradation, position guards on open trades |
| Data source changes API | Medium | Medium | Abstraction layer, API versioning, integration tests |
| Overfitting to historical patterns | High | Medium | Out-of-sample testing, diverse signals, regime detection |
| Regulatory changes | High | Low | Operate within legal frameworks, use regulated exchanges |
| Latency in AI processing | Medium | Medium | Async pipeline, time-boxed analysis, cache recent results |

---

## 14. Success Criteria

| Metric | Target | Measurement |
|--------|--------|-------------|
| Paper trading Sharpe ratio | > 1.5 | After 30 days |
| Paper trading max drawdown | < 10% | After 30 days |
| Paper trading win rate | > 55% | After 30 days |
| System uptime | > 99% | Over any 7-day window |
| Decision latency | < 30 seconds | From signal to decision |
| Model consensus accuracy | > 60% | % of consensus decisions that are profitable |

---

## 15. Open Questions

| # | Question | Status | Notes |
|---|----------|--------|-------|
| 1 | Which specific Telegram channels to monitor? | Open | Needs research & curation |

| 3 | Optimal analysis frequency vs. API cost? | Open | Will calibrate in Phase 1 |
| 4 | Should we support futures/shorts from the start? | Open | Adds complexity, more risk |
| 5 | How to handle exchange-specific quirks (precision, min order size)? | Open | Research per exchange |
| 6 | What is the minimum viable capital for live trading? | Open | Depends on position sizing constraints |
| 7 | Should we add a web dashboard later? | Deferred | Not in MVP scope |

---

## 16. Glossary

| Term | Definition |
|------|-----------|
| **ADR** | Architecture Decision Record |
| **ATR** | Average True Range — volatility indicator |
| **MVRV** | Market Value to Realized Value — on-chain valuation metric |
| **OHLCV** | Open, High, Low, Close, Volume — candle data format |
| **RAG** | Retrieval-Augmented Generation — LLM technique using external knowledge |
| **MCP** | Model Context Protocol — standard for AI-tool integration |
| **Sharpe Ratio** | Risk-adjusted return metric (> 1.0 is good, > 2.0 is excellent) |
| **Kelly Criterion** | Mathematical formula for optimal position sizing |
| **Paper Trading** | Simulated trading without real money |
| **Drawdown** | Decline from peak portfolio value to trough |

---

## Appendix A: Estimated Monthly Costs (Phase 1)

| Service | Plan | Monthly Cost |
|---------|------|-------------|
| Santiment API | **Business Max** | **$399** |
| OpenAI API | Pay-as-you-go (~1M tokens/day) | ~$50-100 |
| Anthropic API | Pay-as-you-go (critical analysis only) | ~$30-50 |
| Google AI API | Pay-as-you-go | ~$10-20 |
| PostgreSQL | Local Docker | $0 |

| Bybit API | Free | $0 |
| Telegram (TDLib) | Free | $0 |
| **Total** | | **~$490-570/mo** |

**Note:** The Santiment Business Max plan ($399/mo) is the largest fixed cost but provides real-time on-chain data critical for automated trading — cheaper plans have a 30-day lag which makes them unsuitable. Twitter/X excluded — Santiment already covers Twitter social data in aggregate, and Telegram channels repost key tweets with minimal delay.

---

## Appendix B: Reference Architecture Diagram

```
+-----------------------------------------------------------------------+
|                              MarketDump                                |
|                                                                       |
|  +------------------+    +------------------+    +------------------+ |
|  |   Data Layer     |    |    AI Layer      |    | Strategy Layer   | |
|  |                  |    |                  |    |                  | |
|  | [Bybit WS+REST]  |--->| [OpenAI]         |--->| [Consensus]      | |
|  | [Santiment GQL]  |    | [Claude]         |    | [Risk Manager]   | |
|  |                  |--->| [Gemini]         |--->| [Position Sizer] | |
|  | [Telegram TDLib] |    | [RAG Engine]     |    | [Paper Executor] | |
|  |                  |    | [Prompt Builder] |    | [Live Executor]  | |
|  +--------+---------+    +--------+---------+    +--------+---------+ |
|           |                       |                       |           |
|           v                       v                       v           |
|  +--------------------------------------------------------------------+
|  |                     Storage Layer (PostgreSQL + pgvector)           |
|  |  [market_events] [decisions] [outcomes] [embeddings] [performance] |
|  +--------------------------------------------------------------------+
|                                                                       |
|  +--------------------------------------------------------------------+
|  |                     Application Layer (CLI)                        |
|  |  [Orchestrator] [Scheduler] [Config] [Logging] [Health Monitor]   |
|  +--------------------------------------------------------------------+
+-----------------------------------------------------------------------+
```
