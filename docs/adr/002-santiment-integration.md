# ADR-002: Santiment API Integration

**Status:** Proposed  
**Date:** 2026-02-22  
**Authors:** Artur Sibagatullin  
**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

---

## 1. Context

Santiment is the primary source of on-chain, social, and development data for MarketDump. We use the **Business Max ($399/month)** plan for real-time access without delays. This ADR describes: which metrics we fetch, why each is needed, how to interpret them, what polling frequency to use, and how all of this is converted into trading signals.

**References:**
- API Endpoint: `https://api.santiment.net/graphql`
- GraphiQL: https://api.santiment.net/graphiql
- Documentation: https://academy.santiment.net/sanapi
- Metrics Catalog: https://academy.santiment.net/metrics
- Fetching Metrics: https://academy.santiment.net/sanapi/fetching-metrics
- Common Queries: https://academy.santiment.net/sanapi/common-queries

---

## 2. Authentication

```
POST https://api.santiment.net/graphql
Headers:
  Content-Type: application/json
  Authorization: Apikey <SANTIMENT_API_KEY>
```

The API key is created in the Santiment personal account. It is stored in `core/config/ApiKeys.kt` as `ApiKeys.SANTIMENT_API_KEY` (see ADR-001, Section 11.3). The file is in `.gitignore`.

---

## 3. GraphQL API Structure

### 3.1 Core Queries

| Query | Purpose |
|-------|---------|
| `getMetric(metric: "...")` | Main query — fetch any metric |
| `allProjects` | List of all supported projects (slug, name, ticker) |
| `allProjectsByFunction(function: $fn)` | Filter projects by dynamic condition |
| `projectBySlug(slug: "...")` | Detailed information about a specific project |
| `historicalBalance(...)` | Historical balance of a specific wallet |
| `topHoldersPercentOfTotalSupply(...)` | Concentration among large holders |

### 3.2 Subfields for `getMetric`

| Subfield | Description | When to Use |
|----------|-------------|-------------|
| `timeseriesData` | Time series (datetime + value) | Primary — historical and current data |
| `aggregatedTimeseriesData` | Single aggregated value for period | Quick checks, screeners |
| `histogramData` | Distribution (e.g., by balances) | Supply distribution analysis |
| `metadata` | Metric information (availableSlugs, intervals, etc.) | Initialization, validation |

### 3.3 Available Intervals

| Interval | Notation | Minimum Plan |
|----------|----------|--------------|
| 5 minutes | `5m` | Business Max |
| 1 hour | `1h` | Business Max |
| 8 hours | `8h` | Business Max |
| 1 day | `1d` | Free |
| 1 week | `1w` | Free |

For our strategy (medium-term, checking every 4 hours), the primary intervals are: **`1h`** and **`1d`**.

---

## 4. Metrics: Complete Catalog

### 4.1 Category: On-Chain Activity

These metrics show the actual usage of the blockchain — how many addresses are active, what transaction volume passes through. Growth in activity = growth in real demand.

#### 4.1.1 `daily_active_addresses`
- **What:** Number of unique addresses participating in transactions per day
- **Why:** Proxy for real demand on the network. DAA growth with stable price = bullish divergence (price will catch up). DAA decline with rising price = bearish divergence (growth is unsustainable)
- **Interval:** `1d`
- **Signal:**
  - DAA rising + price stable → **accumulation, bullish**
  - DAA falling + price rising → **speculative growth, bearish warning**
  - DAA and price rising together → **healthy trend**

```graphql
{
  getMetric(metric: "daily_active_addresses") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-30d"
      to: "utc_now"
      interval: "1d"
    ) { datetime value }
  }
}
```

#### 4.1.2 `transaction_volume`
- **What:** Total volume of tokens moved across the network for the period
- **Why:** Shows how much real value is transferred through the network. Large volume = high activity (can be either buy or sell pressure)
- **Interval:** `1d`
- **Signal:** Analyzed in conjunction with other metrics (direction of flows, NVT)

#### 4.1.3 `velocity`
- **What:** Average number of times each token changed hands during the period
- **Why:** High velocity = token is frequently traded (speculation). Low = HODL sentiment
- **Interval:** `1d`
- **Signal:**
  - Rising velocity + price increase → **speculative overheating**
  - Low velocity + accumulation → **smart money accumulation**

---

### 4.2 Category: Exchange Flow

The most valuable category for short-term trading. When whales send tokens to an exchange — they prepare to sell. When they withdraw — they plan to hold.

#### 4.2.1 `exchange_inflow`
- **What:** Volume of tokens sent to exchange wallets
- **Why:** **Direct indicator of sell pressure.** Large inflow = someone is preparing a major sale
- **Interval:** `1h` (critical), `1d` (trend)
- **Signal:**
  - Sharp inflow spike → **bearish, readiness to sell**
  - Continuously rising inflow → **distribution, bearish trend**

```graphql
{
  getMetric(metric: "exchange_inflow") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-7d"
      to: "utc_now"
      interval: "1h"
    ) { datetime value }
  }
}
```

#### 4.2.2 `exchange_outflow`
- **What:** Volume of tokens withdrawn from exchanges
- **Why:** **Direct indicator of accumulation.** Withdrawal from exchanges = intention to hold long-term
- **Interval:** `1h`, `1d`
- **Signal:**
  - Large outflow → **bullish, accumulation**
  - Outflow exceeds inflow for extended period → **supply squeeze, strong bullish**

#### 4.2.3 `exchange_balance` (= `supply_on_exchanges`)
- **What:** Total balance of tokens on all tracked exchanges
- **Why:** Balance trend. Declining balance = long-term accumulation
- **Interval:** `1d`
- **Signal:**
  - Declining exchange balance over weeks → **strong bullish on medium-term**
  - Rising exchange balance → **distribution, potentially bearish**

#### 4.2.4 `exchange_inflow_per_exchange` / `exchange_outflow_per_exchange`
- **What:** Flows broken down by specific exchanges
- **Why:** Determine WHICH exchange is receiving/losing coins. If our trades are on Bybit — we're interested in Bybit flow
- **Interval:** `1d`

---

### 4.3 Category: Whale Activity

Whales move the market. Their behavior is a leading indicator.

#### 4.3.1 `whale_transaction_count`
- **What:** Number of transactions > $100K (or other threshold) for the period
- **Why:** Sharp growth in whale transactions precedes large price movements
- **Interval:** `1h`, `1d`
- **Signal:**
  - Whale tx spike + exchange inflow → **bearish, whale preparing to sell**
  - Whale tx spike + exchange outflow → **bullish, whale accumulating**
  - Whale tx spike with no clear direction → **alert, watch development**

```graphql
{
  getMetric(metric: "whale_transaction_count_100k_usd_to_inf") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-7d"
      to: "utc_now"
      interval: "1d"
    ) { datetime value }
  }
}
```

#### 4.3.2 `topHoldersPercentOfTotalSupply`
- **What:** Percentage of total supply owned by top-N holders
- **Why:** Rising concentration among top wallets = accumulation. Falling = distribution
- **Interval:** `1d`
- **Query:** Separate query, not through `getMetric`

```graphql
{
  topHoldersPercentOfTotalSupply(
    slug: "bitcoin"
    from: "utc_now-30d"
    to: "utc_now"
    numberOfHolders: 10
  ) {
    datetime
    inExchanges
    outsideExchanges
    inExchangesPercent
    outsideExchangesPercent
  }
}
```

---

### 4.4 Category: Valuation

Metrics that help determine if an asset is overvalued or undervalued.

#### 4.4.1 `mvrv_usd` (MVRV Ratio)
- **What:** Market Value / Realized Value. Compares current market capitalization with the average purchase price of all holders
- **Why:** **Historically the best indicator of tops/bottoms.** If MVRV > 1, the average holder is in profit. The higher — the greater the temptation to lock in profits
- **Interval:** `1d`
- **Signal (for Bitcoin):**
  - MVRV > 3.5 → **heavily overbought, sell zone**
  - MVRV 2.0-3.5 → **overbought, caution**
  - MVRV 1.0-2.0 → **neutral zone**
  - MVRV < 1.0 → **undervalued, buy zone**
  - MVRV < 0.7 → **deep undervaluation, strong buy signal**

**IMPORTANT:** Threshold values differ for different assets. For altcoins, thresholds are typically lower.

```graphql
{
  getMetric(metric: "mvrv_usd") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-365d"
      to: "utc_now"
      interval: "1d"
    ) { datetime value }
  }
}
```

#### 4.4.2 `mvrv_usd_intraday`
- **What:** MVRV with more frequent updates than 1 day
- **Why:** For more responsive reaction to changes
- **Interval:** `1h`

#### 4.4.3 `nvt_ratio` (NVT — Network Value to Transactions)
- **What:** Crypto equivalent of P/E ratio. Market Cap / Transaction Volume
- **Why:** High NVT = network is overvalued relative to its usage
- **Interval:** `1d`
- **Signal:**
  - NVT rising with rising price → **speculative growth, bearish warning**
  - NVT declining → **price growth backed by real usage**

---

### 4.5 Category: Supply & Profitability

#### 4.5.1 `percent_of_total_supply_on_exchanges`
- **What:** Percentage of total supply located on exchanges
- **Why:** Long-term trend. Historically, a decrease in % on exchanges correlates with price increases
- **Interval:** `1d`

#### 4.5.2 `supply_in_profit`
- **What:** Percentage of supply that is currently in profit (last move price < current price)
- **Why:** Extreme values signal tops/bottoms
- **Interval:** `1d`
- **Signal:**
  - Supply in profit > 95% → **euphoria, sell zone**
  - Supply in profit < 50% → **capitulation, buy zone**

#### 4.5.3 `network_realized_profit_loss`
- **What:** Average profit/loss of coins that moved on a given day (sale price vs purchase price)
- **Why:** Shows whether participants are locking in profits or losses
- **Interval:** `1d`
- **Signal:**
  - Large realized profit → **potential peak (profit-taking)**
  - Large realized loss → **capitulation, potential bottom**
  - Switch from loss to profit → **trend reversal**

---

### 4.6 Category: Token Age & Dormancy

These metrics show whether "old" coins are moving. When long-term holders start moving coins — it's a serious signal.

#### 4.6.1 `age_consumed`
- **What:** Quantity of "coin-days" destroyed when coins move. If a coin sat for 100 days and then moved — that's 100 coin-days consumed
- **Why:** **One of the best predictive indicators.** Spikes often precede significant price movements
- **Interval:** `1d`
- **Signal:**
  - Giant age_consumed spike → **something big is coming, large players moving old coins**
  - Combined with exchange inflow → **bearish (old hands selling)**
  - Combined with exchange outflow → **reorganization, neutral**

```graphql
{
  getMetric(metric: "age_consumed") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-30d"
      to: "utc_now"
      interval: "1d"
    ) { datetime value }
  }
}
```

#### 4.6.2 `dormant_circulation_365d`
- **What:** Number of unique tokens that were inactive >= 365 days but moved in this period
- **Why:** If year-old dormant coins start moving — likely OG investors or institutions
- **Interval:** `1d`
- **Variants:** `dormant_circulation_90d`, `dormant_circulation_180d`, `dormant_circulation_365d`, `dormant_circulation_2y`, `dormant_circulation_5y`

#### 4.6.3 `mean_coin_age` / `mean_dollar_invested_age`
- **What:** Average age (in days) of coins/investments on the network
- **Why:** When mean age drops — active movements occur, market is "hot". When rising — HODL phase
- **Interval:** `1d`

---

### 4.7 Category: Social Metrics

Santiment parses **3+ million messages/month** from: Telegram, Twitter, Reddit, BitcoinTalk, Discord, 4chan.

#### 4.7.1 `social_volume_total`
- **What:** Number of documents (messages, posts, tweets) mentioning the asset
- **Why:** Sharp social volume growth often coincides with local tops (retail FOMO)
- **Interval:** `1h`, `1d`
- **Signal:**
  - Sharp social volume spike + price increase → **FOMO, potential local top**
  - Low social volume + price increase → **quiet accumulation, bullish**
  - Social volume spike + price decline → **panic, potential bottom**

```graphql
{
  getMetric(metric: "social_volume_total") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-7d"
      to: "utc_now"
      interval: "1h"
    ) { datetime value }
  }
}
```

#### 4.7.2 `social_dominance_total`
- **What:** Share of discussions of this asset from total crypto discussions (%)
- **Why:** If altcoin sharply gains social dominance — signal of heightened interest
- **Interval:** `1d`
- **Signal:**
  - Social dominance > 2x average → **heightened interest, possible pump**
  - BTC social dominance rising → **risk-off, altcoins may fall**

#### 4.7.3 `sentiment_volume_consumed_total`
- **What:** Difference between positive and negative mentions
- **Why:** Direction of crowd sentiment
- **Interval:** `1h`, `1d`

#### 4.7.4 `weighted_sentiment_total`
- **What:** Sentiment weighted by mention volume. Accounts for both direction and quantity
- **Why:** **Best metric for sentiment analysis.** More resilient to noise than raw sentiment
- **Interval:** `1h`, `1d`
- **Signal (contrarian!):**
  - Extremely positive weighted sentiment → **contrarian bearish (market too optimistic)**
  - Extremely negative weighted sentiment → **contrarian bullish (market too pessimistic)**

---

### 4.8 Category: Development Activity

#### 4.8.1 `dev_activity`
- **What:** Number of GitHub events (commits, PRs, issues, comments), filtered from "noise" (bot commits, forks, etc.)
- **Why:** Shows real development activity of the project. Decline in dev_activity is a red flag
- **Interval:** `1d`
- **Signal:**
  - Stable/rising dev_activity → **fundamentally healthy project**
  - Sharp dev_activity decline → **WARNING: team losing interest**
  - dev_activity doesn't correlate with price, but correlates with long-term viability

#### 4.8.2 `dev_activity_contributors_count`
- **What:** Number of unique contributors for the period
- **Why:** One developer can generate many commits. Growing number of contributors is a more reliable signal
- **Interval:** `1d`, `1w`

---

### 4.9 Category: Derivatives

#### 4.9.1 `funding_rate_busd`
- **What:** Funding rate of perpetual futures contracts. Positive = longs pay shorts, Negative = shorts pay longs
- **Why:** Shows which direction the derivatives market is leaning
- **Interval:** `8h` (standard funding cycle)
- **Signal:**
  - Extremely positive funding → **market overheated with longs, bearish (expect liquidation cascade)**
  - Extremely negative funding → **market overheated with shorts, bullish (short squeeze)**
  - Neutral → **balance**

```graphql
{
  getMetric(metric: "funding_rate_busd") {
    timeseriesData(
      slug: "bitcoin"
      from: "utc_now-7d"
      to: "utc_now"
      interval: "8h"
    ) { datetime value }
  }
}
```

#### 4.9.2 `open_interest`
- **What:** Total value of open futures/perpetual positions
- **Why:** Rising OI + rising price = new money entering (strong trend). Rising OI + falling price = shorts pushing
- **Interval:** `5m`, `1h`
- **Signal:**
  - OI rising + price rising → **strong bullish trend, new buyers**
  - OI rising + price falling → **rise in short positions, bearish**
  - OI drops sharply → **mass position closing (liquidations), volatility**

---

### 4.10 Category: Holder Distribution

#### 4.10.1 `holders_distribution_*`
- **What:** Number of addresses in each balance group
- **Why:** Track which investor categories are accumulating/selling
- **Metric Variants:**

| Metric | Group | Who |
|--------|-------|-----|
| `holders_distribution_0_to_0.001` | 0 - 0.001 BTC | Dust, bots |
| `holders_distribution_0.001_to_0.01` | 0.001 - 0.01 BTC | Micro-investors |
| `holders_distribution_0.01_to_0.1` | 0.01 - 0.1 BTC | Small retail |
| `holders_distribution_0.1_to_1` | 0.1 - 1 BTC | Retail |
| `holders_distribution_1_to_10` | 1 - 10 BTC | Large retail |
| `holders_distribution_10_to_100` | 10 - 100 BTC | Small whales |
| `holders_distribution_100_to_1000` | 100 - 1K BTC | Whales |
| `holders_distribution_1000_to_10000` | 1K - 10K BTC | Large whales |
| `holders_distribution_10000_to_100000` | 10K - 100K BTC | Mega-whales, institutions |

- **Interval:** `1d`
- **Signal:**
  - Rise in addresses in 100-1000 BTC + retail decline → **smart money accumulation, bullish**
  - Rise in retail (0.001-0.1) + large decline → **distribution, bearish**

---

## 5. Polling Strategy and API Call Budget

### 5.1 Business Max Limits

- **80,000 API calls/month** ≈ 2,666 calls/day ≈ 111 calls/hour
- **4,000 calls/minute** (burst)

### 5.2 Polling Schedule

| Category | Metrics | Assets | Polling Interval | Calls/day |
|----------|---------|--------|------------------|-----------|
| Exchange Flow | 3 (inflow, outflow, balance) | 10 | every 1 hour | 720 |
| Whale Activity | 2 (whale_tx, top_holders) | 10 | every 4 hours | 120 |
| Valuation | 3 (mvrv, mvrv_intraday, nvt) | 10 | every 4 hours | 180 |
| Social | 4 (volume, dominance, sentiment, weighted) | 10 | every 2 hours | 480 |
| On-Chain Activity | 3 (daa, tx_volume, velocity) | 10 | every 4 hours | 180 |
| Supply/Profit | 3 (supply_on_exch, supply_in_profit, nrpl) | 10 | every 4 hours | 180 |
| Token Age | 3 (age_consumed, dormant_365d, mean_age) | 10 | every 1 day | 30 |
| Development | 2 (dev_activity, contributors) | 10 | every 1 day | 20 |
| Derivatives | 2 (funding_rate, open_interest) | 10 | every 1 hour | 480 |
| Distribution | 5 groups (key) | 5 | every 1 day | 25 |
| **TOTAL** | | | | **~2,415** |

**Buffer:** ~250 calls/day for ad-hoc queries, deep analysis, errors, and retries.

### 5.3 Batching Strategy

Santiment GraphQL allows multiple queries in a single HTTP call:

```graphql
{
  mvrv: getMetric(metric: "mvrv_usd") {
    timeseriesData(slug: "bitcoin", from: "utc_now-1d", to: "utc_now", interval: "1h") {
      datetime value
    }
  }
  exchangeInflow: getMetric(metric: "exchange_inflow") {
    timeseriesData(slug: "bitcoin", from: "utc_now-1d", to: "utc_now", interval: "1h") {
      datetime value
    }
  }
  socialVolume: getMetric(metric: "social_volume_total") {
    timeseriesData(slug: "bitcoin", from: "utc_now-1d", to: "utc_now", interval: "1h") {
      datetime value
    }
  }
}
```

**One HTTP request counts as one API call**, even if it contains multiple metrics. This is critical for conserving quota.

**Strategy:**
- Group metrics of one slug in one request
- For 10 assets × 1 hour: ~10 requests instead of 30

### 5.4 Optimized Budget with Batching

| Frequency | Requests (with batching) | Calls/day |
|-----------|-------------------------|-----------|
| Every hour (exchange flow + derivatives + social) | 10 slugs × 24h | 240 |
| Every 4 hours (whale + valuation + on-chain + supply) | 10 slugs × 6 | 60 |
| Daily (age + dev + distribution) | 10-15 requests × 1 | 15 |
| **TOTAL with batching** | | **~315** |

With batching we spend **~315 calls/day** instead of 2,415 — **88% buffer** for deep analysis, backtesting, and unexpected situations.

---

## 6. Tracked Assets (Initial Set)

### 6.1 Tier 1 — Always Tracked (Complete Metrics Set)

| Slug | Ticker | Rationale |
|------|--------|-----------|
| `bitcoin` | BTC | Market foundation, defines trend |
| `ethereum` | ETH | #2, DeFi/L2 ecosystem |

### 6.2 Tier 2 — Active Tracking (Primary Metrics)

| Slug | Ticker | Rationale |
|------|--------|-----------|
| `solana` | SOL | Alt-L1 leader, high volatility |
| `binancecoin` | BNB | Utility token of largest exchange |
| `ripple` | XRP | Institutional interest, regulatory narrative |
| `cardano` | ADA | Retail darling, volatile |
| `avalanche` | AVAX | DeFi/infrastructure |
| `chainlink` | LINK | Oracle leader, infrastructure barometer |

### 6.3 Tier 3 — Monitoring (Social + Price Only)

- Dynamic list from **top-20 by market cap**, excluding already tracked
- Updated weekly via `allProjectsByFunction`

### 6.4 Dynamic Addition

If `social_dominance` or `whale_transaction_count` for a Tier 3 coin spikes sharply — automatically promote to Tier 2 for 48 hours for detailed analysis.

---

## 7. Composite Signals

Individual metrics produce noise. Strength comes from combination.

### 7.1 Signal: "Whale Accumulation"

```
IF  exchange_outflow > 2σ above 30d mean
AND whale_transaction_count > 1.5σ above 30d mean
AND exchange_balance declining for 3+ days
THEN → BULLISH signal (confidence: high)
```

### 7.2 Signal: "Distribution / Smart Money Exit"

```
IF  exchange_inflow > 2σ above 30d mean
AND age_consumed spike > 3σ above 90d mean
AND mvrv_usd > 2.5
THEN → BEARISH signal (confidence: high)
```

### 7.3 Signal: "FOMO Top"

```
IF  social_volume_total > 3σ above 30d mean
AND weighted_sentiment_total > 0.8 (extremely positive)
AND funding_rate > 0.05%
AND mvrv_usd > 2.0
THEN → BEARISH signal (confidence: medium-high)
```

### 7.4 Signal: "Capitulation Bottom"

```
IF  network_realized_profit_loss < -2σ (mass realized losses)
AND supply_in_profit < 55%
AND weighted_sentiment_total < -0.5 (extremely negative)
AND exchange_outflow > mean (smart money buying the dip)
THEN → BULLISH signal (confidence: medium-high)
```

### 7.5 Signal: "Derivative Squeeze Setup"

```
IF  funding_rate < -0.03% (shorts paying heavily)
AND open_interest rising
AND exchange_balance declining
THEN → BULLISH (short squeeze incoming, confidence: medium)
```

### 7.6 Signal: "Healthy Trend Continuation"

```
IF  daily_active_addresses trending up (7d MA > 30d MA)
AND dev_activity stable or increasing
AND mvrv_usd between 1.0 and 2.5
AND exchange_balance declining
THEN → BULLISH continuation (confidence: medium)
```

---

## 8. Data Models (Kotlin)

### 8.1 Raw Metric Data

```kotlin
@Serializable
data class SantimentMetricData(
    val metric: String,
    val slug: String,
    val interval: String,
    val dataPoints: List<SantimentDataPoint>
)

@Serializable
data class SantimentDataPoint(
    val datetime: Instant,
    val value: Double
)
```

### 8.2 Processed Signal (internal to `santiment` module)

```kotlin
// santiment/src/.../SantimentSignal.kt — internal model
internal data class SantimentSignal(
    val id: String,
    val timestamp: Instant,
    val slug: String,
    val signalType: SignalType,
    val direction: SignalDirection,     // BULLISH, BEARISH, NEUTRAL
    val confidence: Double,            // 0.0 - 1.0
    val triggeringMetrics: List<MetricSnapshot>,
    val description: String            // human-readable explanation
)

internal enum class SignalType {
    WHALE_ACCUMULATION,
    DISTRIBUTION_EXIT,
    FOMO_TOP,
    CAPITULATION_BOTTOM,
    DERIVATIVE_SQUEEZE,
    HEALTHY_TREND,
    ANOMALY                            // unclassified anomaly
}

internal data class MetricSnapshot(
    val metric: String,
    val currentValue: Double,
    val mean30d: Double,
    val stdDev30d: Double,
    val sigmaDeviation: Double         // how many σ from mean
)
```

### 8.3 Mapping to MarketEvent (core interface)

`SantimentCollectorImpl` converts internal `SantimentSignal` to `MarketEvent` from `core`:

```kotlin
// santiment/src/.../SantimentCollectorImpl.kt
internal fun SantimentSignal.toMarketEvent(): MarketEvent.OnChainMetric {
    return MarketEvent.OnChainMetric(
        id = this.id,
        timestamp = this.timestamp,
        source = DataSource.SANTIMENT,
        symbol = this.slug,
        metricName = this.signalType.name,
        value = this.confidence,
        metadata = mapOf(
            "direction" to this.direction.name,
            "description" to this.description,
            "triggeringMetrics" to this.triggeringMetrics.joinToString(";") { it.metric }
        )
    )
}
```

**Principle:** All internal models live inside the module. Only `MarketEvent` is exposed (defined in `core`). `pipeline` and `ai-engine` work only with `MarketEvent`, unaware of `SantimentSignal`.

---

## 9. Error Handling & Resilience

### 9.1 Retry Strategy

| Error | Strategy |
|-------|----------|
| HTTP 429 (Rate Limited) | Exponential backoff: 1s, 2s, 4s, 8s, max 3 retries |
| HTTP 5xx (Server Error) | Retry 3x with backoff, then skip and log |
| Network Timeout (>10s) | Retry 2x, then skip |
| GraphQL errors | Log, don't retry (usually bad query) |
| Empty data | Log warning, use last known value |

### 9.2 Circuit Breaker

If > 5 consecutive errors for one metric/slug — disable that poll for 30 minutes, notify in log. This prevents wasting API calls on unavailable metrics.

### 9.3 Graceful Degradation

If Santiment API is completely unavailable:
- Continue working with Bybit data (price/volume)
- Use last known Santiment metric values (marked "stale")
- Raise confidence threshold for decisions (require 0.8 instead of 0.6)
- Log degraded mode

---

## 10. Caching Strategy

| Data | TTL | Rationale |
|------|-----|-----------|
| `1h` interval data | 55 minutes | Updates every hour |
| `1d` interval data | 23 hours | Updates once per day |
| Metadata (availableSlugs) | 24 hours | Rarely changes |
| allProjects list | 7 days | New projects appear infrequently |
| Statistical baselines (mean, σ) | 4 hours | Recalculated from historical data |

Cache in memory (in-memory) + persist to PostgreSQL for cold start.

---

## 11. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Do we need `mvrv_usd_z_score` separately or calculate it ourselves? | Open |
| 2 | Which altcoins to add to Tier 2 by default? | Open |
| 3 | Threshold values σ for signals — calibrate on historical data? | Open |
| 4 | Use `allProjectsByFunction` for automatic screening? | Open |
| 5 | Include `historicalBalance` for tracking specific whale wallets? | Open |
