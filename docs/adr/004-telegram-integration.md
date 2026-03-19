# ADR-004: Telegram Integration

**Status:** Proposed  
**Date:** 2026-02-22  
**Authors:** Artur Sibagatullin  
**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

---

## 1. Context

Telegram is the primary channel for the crypto community. Market-critical news (regulatory decisions, hacks, listings, macroeconomic events, geopolitical developments) often appears on Telegram **before** mainstream media. We need to automatically collect posts from key channels and analyze them through AI to generate trading signals.

### 1.1 Key Decision: Bot API vs TDLib (Client API)

| Criteria | Bot API | TDLib (Client API) |
|----------|---------|-------------------|
| Read public channels | **No** (bot must be channel admin) | **Yes** (subscribe as regular user) |
| Historical post retrieval | No | **Yes** (`getChatHistory`) |
| Number of channels | Limited to channels where bot is admin | **Unlimited** (any public channel) |
| Authorization | Bot token | Phone number + API ID/hash |
| Complexity | Simple | Medium |
| Risks | None | Potential account ban if abused |
| Kotlin library | Ktor HTTP client | **td-ktx** (coroutines wrapper) |

### 1.2 Decision

**Use TDLib through td-ktx** (Kotlin coroutines wrapper).

**Rationale:**
- Bot API **cannot** read channels without admin rights — this is a dealbreaker
- We need to subscribe to 20-50 public channels — Bot API would require admin access to each (unrealistic)
- TDLib enables `searchPublicChat` → `joinChat` → `getChatHistory` + real-time `updateNewMessage`
- td-ktx provides native Kotlin coroutines, suspend functions, and Flows

**References:**
- TDLib: https://core.telegram.org/tdlib
- td-ktx: https://tdlibx.github.io/td-ktx/docs/libtd-ktx
- TDLib API Reference: https://core.telegram.org/tdlib/docs
- Telegram API Terms: https://core.telegram.org/api/terms

---

## 2. TDLib Setup & Authentication

### 2.1 Obtaining API Credentials

1. Go to https://my.telegram.org
2. Log in using your phone number
3. Navigate to "API development tools"
4. Create an application → obtain `api_id` (integer) and `api_hash` (string)

**IMPORTANT:** Use a **dedicated Telegram account** (separate phone number) for MarketDump, not your personal account — to avoid losing personal messages in case of account ban.

**Operational note:** Register and warm up this account as a normal user first, then join channels gradually (5-10/day) instead of subscribing to everything at once.

### 2.2 Configuration

Credentials are stored in `core/config/ApiKeys.kt` (see ADR-001, Section 11.3):

```kotlin
object ApiKeys {
    const val TELEGRAM_API_ID = 12345678
    const val TELEGRAM_API_HASH = "abcdef1234567890abcdef1234567890"
    const val TELEGRAM_PHONE_NUMBER = "+79001234567"
}
```

Directory for the TDLib database:
```
./data/tdlib
```

### 2.3 TDLib Initialization

```kotlin
val telegramFlow = TelegramFlow()

// Configure TDLib parameters
telegramFlow.send(TdApi.SetTdlibParameters().apply {
    apiId = ApiKeys.TELEGRAM_API_ID
    apiHash = ApiKeys.TELEGRAM_API_HASH
    databaseDirectory = "./data/tdlib"
    useMessageDatabase = true       // cache messages
    useSecretChats = false          // secret chats not needed
    systemLanguageCode = "en"
    deviceModel = "MarketDump Server"
    applicationVersion = "1.0.0"
})

// Authenticate with phone number (once only, session is persisted)
telegramFlow.send(TdApi.SetAuthenticationPhoneNumber().apply {
    phoneNumber = ApiKeys.TELEGRAM_PHONE_NUMBER
})

// After entering the SMS code — session is saved in databaseDirectory
// Subsequent restarts do NOT require re-authentication
```

### 2.4 Session

TDLib persists the session in `databaseDirectory`. After initial authentication (SMS code entry), subsequent runs **do not require** re-authentication. The session remains active as long as:
- Not manually revoked in Telegram settings
- Less than ~6 months of inactivity has passed
- The account is not blocked

---

## 3. Channel Subscription

### 3.1 Search and Subscribe

```kotlin
// Find channel by username
suspend fun findChannel(username: String): TdApi.Chat {
    val chat = telegramFlow.send(TdApi.SearchPublicChat(username))
    return chat
}

// Subscribe to channel (if not already subscribed)
suspend fun joinChannel(chatId: Long) {
    telegramFlow.send(TdApi.JoinChat(chatId))
}
```

### 3.2 Retrieving History

```kotlin
// Download the latest N messages from a channel
suspend fun getHistory(chatId: Long, limit: Int = 100): List<TdApi.Message> {
    val messages = telegramFlow.send(TdApi.GetChatHistory().apply {
        this.chatId = chatId
        this.fromMessageId = 0    // 0 = from the latest message
        this.offset = 0
        this.limit = limit
        this.onlyLocal = false    // false = fetch from server
    })
    return messages.messages.toList()
}
```

### 3.3 Real-Time Receiving New Posts

```kotlin
// Subscribe to new messages (Flow)
val newMessages: Flow<TdApi.UpdateNewMessage> = telegramFlow
    .updates()
    .filterIsInstance<TdApi.UpdateNewMessage>()
    .filter { update ->
        update.message.chatId in monitoredChannelIds
    }
```

---

## 4. Channel Categories

### 4.1 Category: Whale Alerts & On-Chain

Automated channels that publish large transactions and on-chain events.

| Channel | Username | Description | Value |
|---------|----------|-------------|-------|
| Whale Alert | `@whale_alert_io` | Largest transaction tracker, 330K+ followers | Instant alerts for >$1M movements |
| Lookonchain | `@lookonchain` | On-chain analytics, smart money actions | Contextual analysis of whale movements |
| Spot On Chain | `@spotonchain` | Large wallet tracking, institutional flows | Institutional accumulation/distribution |

**What we extract:** Transaction amounts, direction (to/from exchange), addresses (known vs unknown), analyst comments.

**How we process:** Parse text → extract (amount, coin, direction, exchange) → generate `MarketEvent.NewsSignal` → send to AI for significance assessment.

### 4.2 Category: Macro & Geopolitics

Channels covering macroeconomics and geopolitics that impact crypto markets.

| Channel | Username (examples) | Description | Value |
|---------|----------|-------------|-------|
| ZeroHedge | `@zaborona_zerodge` / alternatives | Financial news, macro | Fast news on rates, inflation |
| The Block | `@TheBlock__` | Crypto news, regulation | Regulatory decisions, ETF news |
| Wu Blockchain | `@WuBlockchain` | Asian crypto news | China/Hong Kong regulation, mining |
| CoinDesk | `@CoinDesk` | Mainstream crypto news | General market context |
| Macro channels | To be identified | Macro: CPI, FOMC, Jobs, GDP | Fed rates, inflation → risk on/off |

**What we extract:** News text, keywords, publication time.

**How we process:** Full text → AI analysis → determine: (1) crypto relevance, (2) sentiment, (3) potential price impact, (4) urgency of response.

### 4.3 Category: Crypto News & Analysis

Channels with analytics and expert commentary.

| Channel | Username (examples) | Description | Value |
|---------|----------|-------------|-------|
| Santiment Insights | `@santaborka` / alternatives | Santiment's own analytics | On-chain insights (supplement API) |
| Glassnode Alerts | (to be identified) | On-chain analytics | Additional on-chain source |
| Crypto analysts | Identify 5-10 | Individual analyst channels | Expert opinions |

### 4.4 Category: Exchange Announcements

| Channel | Username | Description | Value |
|---------|----------|-------------|-------|
| Bybit Announcements | `@Bybit_Announcements` | Official Bybit announcements | Listings, delistings, maintenance |
| Binance Announcements | `@binaborka` | Official Binance announcements | Largest exchange, listings move prices |

**What we extract:** New coin listings (pump signal), delistings (dump signal), updates, warnings.

### 4.5 Summary Table

| Category | Count | Post Frequency | Priority | Latency Requirement |
|----------|-------|---------------|----------|-------------------|
| Whale Alerts | 3-5 | 50-200/day | **P0** | < 10 sec |
| Exchange Announcements | 2-3 | 1-5/day | **P0** | < 30 sec |
| Macro & Geopolitics | 3-5 | 10-30/day | **P1** | < 1 min |
| Crypto News | 5-10 | 20-50/day | **P1** | < 5 min |
| Analyst Opinions | 5-10 | 5-20/day | **P2** | < 15 min |
| **TOTAL** | **20-35** | **~100-300/day** | | |

---

## 5. Message Parsing

### 5.1 Message Types in Telegram

| TDLib Type | Description | Action |
|------------|-------------|--------|
| `MessageText` | Text message | **Primary type** — parse text |
| `MessagePhoto` | Photo + caption | Extract caption (text), ignore photo in MVP |
| `MessageVideo` | Video + caption | Extract caption |
| `MessageDocument` | Document + caption | Extract caption |
| `MessageAnimation` | GIF + caption | Extract caption |
| `MessagePoll` | Poll | Ignore |
| `MessageSticker` | Sticker | Ignore |

### 5.2 Text Extraction

```kotlin
fun extractText(message: TdApi.Message): String? {
    return when (val content = message.content) {
        is TdApi.MessageText -> content.text.text
        is TdApi.MessagePhoto -> content.caption.text.takeIf { it.isNotBlank() }
        is TdApi.MessageVideo -> content.caption.text.takeIf { it.isNotBlank() }
        is TdApi.MessageDocument -> content.caption.text.takeIf { it.isNotBlank() }
        is TdApi.MessageAnimation -> content.caption.text.takeIf { it.isNotBlank() }
        else -> null
    }
}
```

### 5.3 Entity Extraction (URLs, Mentions, Hashtags)

Telegram provides structured entities in text:

```kotlin
fun extractEntities(formattedText: TdApi.FormattedText): ParsedEntities {
    val urls = mutableListOf<String>()
    val mentions = mutableListOf<String>()
    val hashtags = mutableListOf<String>()
    val cashtags = mutableListOf<String>()

    for (entity in formattedText.entities) {
        val text = formattedText.text.substring(
            entity.offset, entity.offset + entity.length
        )
        when (entity.type) {
            is TdApi.TextEntityTypeUrl -> urls += text
            is TdApi.TextEntityTypeTextUrl -> urls += (entity.type as TdApi.TextEntityTypeTextUrl).url
            is TdApi.TextEntityTypeMention -> mentions += text
            is TdApi.TextEntityTypeHashtag -> hashtags += text
            is TdApi.TextEntityTypeCashtag -> cashtags += text   // $BTC, $ETH
        }
    }

    return ParsedEntities(urls, mentions, hashtags, cashtags)
}
```

**Cashtags** (`$BTC`, `$ETH`) are particularly valuable — direct binding of post to asset.

### 5.4 Whale Alert Message Parsing

Whale Alert posts follow a standard format:

```
🚨 1,000 #BTC (95,234,000 USD) transferred from #Binance to unknown wallet
```

Regex parsing:

```kotlin
val whaleAlertPattern = Regex(
    """(\d[\d,]*\.?\d*)\s+#(\w+)\s+\(([\d,]+)\s+USD\)\s+transferred\s+from\s+#?(\w+)\s+to\s+#?(\w+)"""
)

data class WhaleAlertParsed(
    val amount: Double,
    val coin: String,
    val usdValue: Double,
    val from: String,
    val to: String,
    val direction: FlowDirection  // TO_EXCHANGE, FROM_EXCHANGE, EXCHANGE_TO_EXCHANGE, UNKNOWN
)
```

Direction is determined by known exchange names: if `from` = "Binance"/"Bybit"/"Coinbase"/... → `FROM_EXCHANGE` (bullish). If `to` = exchange → `TO_EXCHANGE` (bearish).

---

## 6. AI Processing Pipeline

### 6.1 Not All Messages Are Equally Useful

Out of ~100-300 messages/day, the vast majority is noise. AI filters and evaluates.

### 6.2 Two-Stage Processing

```
[Raw Telegram Message]
    |
    v
[Stage 1: Fast Filter (GPT-5.2, inexpensive)]
    - Relevant for crypto trading? (yes/no)
    - If yes: urgency (immediate/hours/days)
    - If no: drop
    |
    v (only relevant messages)
[Stage 2: Deep Analysis (Claude Opus 4.6, for important)]
    - Sentiment: bullish/bearish/neutral
    - Affected assets: [BTC, ETH, ...]
    - Impact magnitude: low/medium/high/critical
    - Time horizon: minutes/hours/days/weeks
    - Confidence: 0.0-1.0
    - Recommended action: buy/sell/hold/watch
    - Reasoning: detailed explanation
```

### 6.3 Stage 1 Prompt (Fast Filter)

```
You are a crypto market relevance filter. Given a Telegram channel post, determine:
1. Is this relevant for crypto trading decisions? (yes/no)
2. If yes, what is the urgency? (immediate/hours/days)
3. Brief one-line summary.

Rules:
- Whale alerts >$1M are ALWAYS relevant with urgency=immediate
- Exchange listing/delisting announcements are ALWAYS relevant with urgency=immediate  
- Fed rate decisions, CPI data, major geopolitical events are relevant
- Generic shilling, opinions without data, memes are NOT relevant
- Price predictions without on-chain/macro backing are NOT relevant

Respond in JSON: {"relevant": bool, "urgency": str|null, "summary": str}
```

**Cost estimate:** ~100-300 messages/day × ~200 tokens/message × $1.75/1M input = **~$0.05-0.10/day**. Extremely affordable.

### 6.4 Stage 2 Prompt (Deep Analysis)

```
You are a senior crypto analyst at a quantitative trading firm. Analyze this news/alert 
and assess its potential impact on crypto markets.

Context:
- Current BTC price: {price}
- Current market sentiment: {sentiment}
- Our open positions: {positions}
- Recent related events: {rag_context}

News/Alert:
{message_text}

Source channel: {channel_name} (category: {channel_category})

Provide analysis in JSON:
{
  "sentiment": "bullish|bearish|neutral",
  "affected_assets": [{"symbol": "BTC", "impact": "high", "direction": "bearish"}],
  "impact_magnitude": "low|medium|high|critical",
  "time_horizon": "minutes|hours|days|weeks",
  "confidence": 0.0-1.0,
  "key_factors": ["factor1", "factor2"],
  "recommended_action": "buy|sell|hold|watch|reduce_exposure",
  "reasoning": "detailed chain-of-thought analysis"
}
```

**Cost estimate:** ~20-50 relevant messages/day × ~1000 tokens/message → **~$1-3/day** on GPT-5.2, or **$5-15/day** if using Claude for critical.

---

## 7. Signal Generation

### 7.1 From Telegram Post → MarketEvent

```kotlin
@Serializable
data class TelegramNewsSignal(
    val messageId: Long,
    val channelId: Long,
    val channelUsername: String,
    val channelCategory: ChannelCategory,
    val timestamp: Instant,
    val rawText: String,
    val parsedEntities: ParsedEntities,
    val whaleAlertData: WhaleAlertParsed? = null,

    // AI Stage 1 results
    val isRelevant: Boolean,
    val urgency: Urgency?,
    val summary: String?,

    // AI Stage 2 results (null if not relevant or not yet analyzed)
    val deepAnalysis: NewsDeepAnalysis? = null
)

@Serializable
enum class ChannelCategory {
    WHALE_ALERT,
    EXCHANGE_ANNOUNCEMENT,
    MACRO_GEOPOLITICS,
    CRYPTO_NEWS,
    ANALYST_OPINION
}

@Serializable
enum class Urgency {
    IMMEDIATE,  // React within minutes
    HOURS,      // React within hours
    DAYS        // Informational, affect medium-term view
}
```

### 7.2 Composite Signals from Telegram

#### Signal: "Whale Dump Incoming"

```
IF  Whale Alert: >$10M moved TO exchange
AND Santiment exchange_inflow spike (ADR-002)
AND Multiple such alerts within 1 hour
THEN → BEARISH signal (confidence: high)
     → Action: tighten stop-losses, reduce exposure
```

#### Signal: "Exchange Listing Pump"

```
IF  Bybit/Binance announces new listing
AND Coin has low market cap (<$1B)
AND Listing is for derivatives (futures)
THEN → BULLISH signal for that specific coin (confidence: medium)
     → Action: consider small long position before listing goes live
     → Time horizon: hours to 1 day
```

#### Signal: "Macro Risk-Off"

```
IF  Fed announces rate hike (or hawkish stance)
OR  Major geopolitical escalation
OR  CPI data higher than expected
THEN → BEARISH for all crypto (confidence: medium-high)
     → Action: reduce exposure, tighten stops
     → Correlate with Santiment social_volume spike for confirmation
```

#### Signal: "Regulatory Positive"

```
IF  ETF approval news
OR  Major country adopts crypto-friendly regulation
OR  Institutional adoption announcement
THEN → BULLISH (confidence: medium)
     → Action: watch for confirmation from on-chain data
     → If Santiment whale accumulation confirms → increase position
```

---

## 8. Rate Limiting & Safety

### 8.1 TDLib Telegram Limits

| Action | Limit | Our Usage |
|--------|-------|----|
| Join channels | ~20 channels/day for new account, then more | Subscribe once during setup |
| getChatHistory | No hard limit, but TDLib throttles automatically | Fetch history on first run |
| Receiving updates | Unlimited (push model) | Primary operation mode |
| Flood wait | Automatic from Telegram on abuse | Respect pauses, don't spam requests |

### 8.2 Anti-Ban Strategy

Telegram can block an account for suspicious activity. Our measures:

| Rule | Description |
|------|-------------|
| Dedicated account | Use a designated number, not personal |
| Natural behavior | Don't subscribe to 50 channels at once — gradually, 5-10/day |
| No spam | Don't send messages, only read |
| Request delays | `getChatHistory` with 2-5 sec delay between channels |
| No mass scraping | Don't download full history — only last 100 messages on startup |
| Use official TDLib | Not custom MTProto client |
| Respect Telegram ToS | Don't collect personal data, don't spam, don't broadcast |
| Monitor FloodWait | If Telegram returns `FloodWait` — respect the timeout |

### 8.3 FloodWait Handling

```kotlin
try {
    telegramFlow.send(request)
} catch (e: TdApi.Error) {
    if (e.code == 420) {  // FLOOD_WAIT
        val waitSeconds = e.message.substringAfter("FLOOD_WAIT_").toIntOrNull() ?: 60
        logger.warn("Telegram FloodWait: waiting ${waitSeconds}s")
        delay(waitSeconds * 1000L)
        // Retry after wait
        telegramFlow.send(request)
    }
}
```

---

## 9. Data Models (Kotlin)

### 9.1 Channel Configuration

```kotlin
@Serializable
data class TelegramChannelConfig(
    val username: String,                    // e.g. "whale_alert_io"
    val category: ChannelCategory,
    val priority: Priority,                  // P0, P1, P2
    val enabled: Boolean = true,
    val aiProcessingStage: AiStage = AiStage.FAST_FILTER,  // default: Stage 1
    val customParserType: CustomParserType? = null           // e.g. WHALE_ALERT format
)

@Serializable
enum class AiStage {
    FAST_FILTER,     // Stage 1 only
    DEEP_ANALYSIS    // Stage 1 + Stage 2
}

@Serializable
enum class CustomParserType {
    WHALE_ALERT,          // structured whale transaction format
    EXCHANGE_ANNOUNCEMENT // listing/delisting structured format
}
```

### 9.2 Channel Registry (config file)

```kotlin
val defaultChannels = listOf(
    // Whale Alerts (P0)
    TelegramChannelConfig(
        username = "whale_alert_io",
        category = ChannelCategory.WHALE_ALERT,
        priority = Priority.P0,
        aiProcessingStage = AiStage.DEEP_ANALYSIS,
        customParserType = CustomParserType.WHALE_ALERT
    ),
    TelegramChannelConfig(
        username = "lookonchain",
        category = ChannelCategory.WHALE_ALERT,
        priority = Priority.P0,
        aiProcessingStage = AiStage.DEEP_ANALYSIS
    ),

    // Exchange Announcements (P0)
    TelegramChannelConfig(
        username = "Bybit_Announcements",
        category = ChannelCategory.EXCHANGE_ANNOUNCEMENT,
        priority = Priority.P0,
        aiProcessingStage = AiStage.DEEP_ANALYSIS,
        customParserType = CustomParserType.EXCHANGE_ANNOUNCEMENT
    ),

    // Crypto News (P1)
    TelegramChannelConfig(
        username = "TheBlock__",
        category = ChannelCategory.CRYPTO_NEWS,
        priority = Priority.P1,
        aiProcessingStage = AiStage.FAST_FILTER
    ),
    TelegramChannelConfig(
        username = "WuBlockchain",
        category = ChannelCategory.CRYPTO_NEWS,
        priority = Priority.P1,
        aiProcessingStage = AiStage.FAST_FILTER
    ),

    // Macro (P1)
    // ... add as good channels are discovered

    // Analyst Opinions (P2)
    // ... add as channels are curated
)
```

### 9.3 Processed Message

```kotlin
@Serializable
data class ProcessedTelegramMessage(
    val id: String,                           // "${channelId}_${messageId}"
    val channelUsername: String,
    val channelCategory: ChannelCategory,
    val messageId: Long,
    val timestamp: Instant,
    val rawText: String,
    val entities: ParsedEntities,

    // Structured data (if applicable)
    val whaleAlert: WhaleAlertParsed? = null,

    // AI analysis results
    val relevance: RelevanceResult,           // Stage 1
    val deepAnalysis: NewsDeepAnalysis? = null // Stage 2 (if eligible)
)

@Serializable
data class RelevanceResult(
    val isRelevant: Boolean,
    val urgency: Urgency?,
    val summary: String?,
    val processedAt: Instant
)

@Serializable
data class NewsDeepAnalysis(
    val sentiment: Sentiment,
    val affectedAssets: List<AffectedAsset>,
    val impactMagnitude: ImpactMagnitude,
    val timeHorizon: TimeHorizon,
    val confidence: Double,
    val keyFactors: List<String>,
    val recommendedAction: RecommendedAction,
    val reasoning: String,
    val aiProvider: String,                    // which model was used
    val processedAt: Instant
)

@Serializable
internal data class AffectedAsset(
    val symbol: String,
    val impact: ImpactMagnitude,
    val direction: SignalDirection
)
```

### 9.4 Mapping to MarketEvent (core interface)

`TelegramCollectorImpl` converts internal `ProcessedTelegramMessage` to `MarketEvent.NewsSignal` from `core`:

```kotlin
// telegram/src/.../TelegramCollectorImpl.kt
internal fun ProcessedTelegramMessage.toMarketEvent(): MarketEvent.NewsSignal {
    return MarketEvent.NewsSignal(
        id = this.id,
        timestamp = this.timestamp,
        source = DataSource.TELEGRAM,
        title = this.relevance.summary ?: this.rawText.take(100),
        content = this.rawText,
        sentiment = this.deepAnalysis?.sentiment,
        relevanceScore = this.deepAnalysis?.confidence,
        tags = buildList {
            add(this@toMarketEvent.channelCategory.name)
            this@toMarketEvent.entities.cashtags.forEach { add(it) }
            this@toMarketEvent.entities.hashtags.forEach { add(it) }
        }
    )
}
```

**Principle:** All internal Telegram models (`ProcessedTelegramMessage`, `WhaleAlertParsed`, `RelevanceResult`, etc.) live inside the `telegram` module. Only `MarketEvent.NewsSignal` is exposed outside via `DataCollector.events()`.

---

## 10. Architecture

### 10.1 Component Diagram

```
[TDLib Native] <--> [td-ktx Wrapper]
                          |
                          v
                [TelegramCollector]
                    |           |
              [joinChat]    [updateNewMessage Flow]
              (startup)         |
                                v
                    [Message Parser]
                        |       |
              (structured)  (raw text)
                    |           |
                    v           v
            [Whale Parser]  [Text Extractor]
                    |           |
                    +-----------+
                          |
                          v
                [AI Processing Pipeline]
                    |               |
              [Stage 1]         [Stage 2]
              (Fast Filter)     (Deep Analysis)
                    |               |
                    v               v
                [Signal Generator]
                          |
                          v
                [EventBus → SharedFlow]
                    |           |
                    v           v
              [Storage]   [Decision Engine]
```

### 10.2 Lifecycle

```
1. Startup:
   - Initialize TDLib
   - Authenticate (or restore session)
   - For each channel in config:
     - searchPublicChat(username)
     - joinChat(chatId) if not already joined
     - getChatHistory(chatId, limit=50) → backfill recent messages
   - Start listening for updateNewMessage

2. Runtime:
   - Receive updateNewMessage events via Flow
   - Filter by monitored channel IDs
   - Parse message text + entities
   - Run through AI processing pipeline
   - Emit MarketEvent.NewsSignal to EventBus

3. Shutdown:
   - Close TDLib client gracefully
   - Session persists in databaseDirectory
```

---

## 11. Storage

### 11.1 PostgreSQL Tables

```sql
-- Raw messages (for audit and replay)
CREATE TABLE telegram_messages (
    id TEXT PRIMARY KEY,                    -- "{channelId}_{messageId}"
    channel_username TEXT NOT NULL,
    channel_category TEXT NOT NULL,
    message_id BIGINT NOT NULL,
    chat_id BIGINT NOT NULL,
    timestamp TIMESTAMPTZ NOT NULL,
    raw_text TEXT NOT NULL,
    entities JSONB,                         -- parsed entities
    whale_alert_data JSONB,                 -- structured whale data (if applicable)
    created_at TIMESTAMPTZ DEFAULT NOW()
);

-- AI analysis results
CREATE TABLE telegram_analysis (
    id TEXT PRIMARY KEY REFERENCES telegram_messages(id),
    is_relevant BOOLEAN NOT NULL,
    urgency TEXT,
    summary TEXT,
    deep_analysis JSONB,                    -- full NewsDeepAnalysis
    ai_provider TEXT,
    processing_cost_usd DECIMAL(10,6),      -- track AI costs
    created_at TIMESTAMPTZ DEFAULT NOW()
);

-- Channel monitoring config
CREATE TABLE telegram_channels (
    username TEXT PRIMARY KEY,
    chat_id BIGINT,                         -- resolved after first join
    category TEXT NOT NULL,
    priority TEXT NOT NULL,
    enabled BOOLEAN DEFAULT TRUE,
    joined_at TIMESTAMPTZ,
    last_message_at TIMESTAMPTZ,
    total_messages_received BIGINT DEFAULT 0,
    total_relevant_messages BIGINT DEFAULT 0
);
```

### 11.2 Retention

| Data | Retention Period |
|------|-----------------|
| Raw messages (relevant) | 1 year |
| Raw messages (irrelevant) | 30 days |
| AI analysis results | 1 year |
| Channel stats | Forever |

---

## 12. Estimated Costs

| Component | Cost/day | Cost/month |
|-----------|----------|-----------|
| Telegram (TDLib) | $0 | $0 |
| SIM card (dedicated number) | — | ~$5 (one-time + minimal plan) |
| AI Stage 1 (GPT-5.2, all messages) | ~$0.05-0.10 | ~$1.50-3.00 |
| AI Stage 2 (GPT-5.2, relevant only) | ~$1-3 | ~$30-90 |
| AI Stage 2 (Claude, critical only) | ~$2-5 | ~$60-150 |
| **TOTAL** | | **~$90-240/mo** |

**Optimization:** Use Claude for Stage 2 only on P0 channels (whale alerts, exchange announcements). Everything else uses GPT-5.2.

---

## 13. Risks & Mitigations

| Risk | Impact | Mitigation |
|------|--------|-----------|
| Account banned by Telegram | High | Dedicated account, natural behavior, backup number |
| Channel became private | Medium | Availability monitoring, fallback channels |
| Channel closed/renamed | Low | Periodic checks, alert if channel unavailable |
| Fake news / manipulation | High | Multi-source verification, AI fact-checking, confidence thresholds |
| AI hallucination in analysis | Medium | Structured output, confidence scoring, cross-check with Santiment data |
| TDLib session expires | Low | Auto-detect, alert for manual re-auth |
| Flood of spam messages | Low | Category-based filtering, Stage 1 filter drops irrelevant |

---

## 14. Channel Curation (Manual Process)

The list of channels is a **living artifact** that needs to be curated:

### 14.1 Adding a New Channel

1. Find channel (recommendations, crypto community, search)
2. Manually evaluate the latest 50 posts:
   - Information quality
   - Speed (faster than others?)
   - Signal-to-noise ratio
   - Any obvious shilling?
3. Add to `telegram_channels` with `enabled=false`
4. Run in trial mode for 7 days
5. Evaluate: % relevant messages, accuracy of AI analysis
6. If > 20% of posts are relevant → set `enabled=true`

### 14.2 Removing a Channel

- If < 5% relevant messages over 30 days → disable
- If AI analysis shows consistently wrong signals → disable
- If channel starts shilling → disable immediately

### 14.3 Channel Quality Metrics

```kotlin
data class ChannelQualityMetrics(
    val username: String,
    val totalMessages30d: Int,
    val relevantMessages30d: Int,
    val relevanceRate: Double,           // relevant / total
    val averageUrgency: Double,          // avg urgency of relevant messages
    val signalAccuracy: Double,          // % of signals that led to correct decisions
    val averageLatency: Duration,        // how fast compared to other sources
    val lastActiveAt: Instant
)
```

---

## 15. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Which specific channels for macro/geopolitics? Need to research and curate | Open |
| 2 | Do we need to parse images (OCR) for chart screenshots? | Lean: no in MVP |
| 3 | Should we add forwarded message detection (same post across channels)? | Open: yes, for deduplication |
| 4 | How to handle edited messages (Telegram allows editing)? | Open: track `updateMessageEdited` |
| 5 | Do we need a backup Telegram account in case of ban? | Lean: yes, keep spare number |
| 6 | Should we enable Telegram Premium for increased limits? | Open: investigate |
| 7 | How to determine optimal number of channels (trade-off: more data vs more noise)? | Open: calibrate in Phase 1 |
