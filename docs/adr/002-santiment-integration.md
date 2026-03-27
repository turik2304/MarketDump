---
status: draft
date: 2026-03-27
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-002: Santiment GraphQL Integration for On-Chain, Social, and Development Analytics

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

## 1. Context

Santiment is the primary source of on-chain, social, and development data for MarketDump. We use **Business Max ($399/mo)** for real-time access without delays. This ADR describes: which metrics we fetch, polling strategy, composite signal detection, and how signals feed into the self-teaching loop.

**References:**
- API: `https://api.santiment.net/graphql`
- GraphiQL: https://api.santiment.net/graphiql
- Docs: https://academy.santiment.net/sanapi
- Metrics: https://academy.santiment.net/metrics

**Cost of inaction:** Without on-chain data, the system relies solely on price action — the same information available to every retail trader. On-chain metrics (whale movements, exchange flows, MVRV) provide alpha that price charts alone cannot.

**Success metric:** Santiment-derived composite signals must improve decision quality vs a price/volume-only baseline. If a metric category does not demonstrably improve outcomes after 90 days, it should be pruned to reduce cost and noise.

---

## 2. Decision Drivers

1. **Real-time data access** — 30-day lag on cheaper plans is unusable for automated trading.
2. **API budget efficiency** — 80K calls/month must cover 10 assets × 43 metrics × multiple frequencies.
3. **Signal quality over quantity** — Individual metrics produce noise; composite signals are more reliable.
4. **Calibratable confidence** — Thresholds must be adjustable based on empirical accuracy, not hardcoded.
5. **Graceful degradation** — System must continue with stale data if API unavailable.
6. **Dynamic asset tracking** — Asset list should support promotion/demotion based on market activity.
7. **Temporal alignment** — Each metric category must declare freshness, lag, and valid decision horizon to prevent misleading composites.

---

## 3. Options Considered

### Option A: Raw Metric Forwarding

Fetch metrics, forward raw values to AI engine. No signal detection in the module.

### Option B: Composite Signals with Static Thresholds (original implementation)

Rule-based detection with hardcoded sigma thresholds and confidence scores.

### Option C: Composite Signals with Self-Calibrating Thresholds

Same rules, but thresholds loaded from a calibration store updated by the self-teaching loop.

### Comparison

| Driver | A: Raw Forwarding | B: Static Thresholds | C: Self-Calibrating |
|---|---|---|---|
| Real-time access | Same | Same | Same |
| API efficiency | Same batching | Same batching | Same batching |
| Signal quality | LLM-dependent, inconsistent | Good but static | Adapts to changing conditions |
| Calibratable confidence | N/A | Hardcoded weights | Weights evolve from outcomes |
| Graceful degradation | Same | Same | Same + falls back to defaults |
| Dynamic assets | Same | Hardcoded list | Adjusts based on signal quality |
| Temporal alignment | N/A | Not enforced | Can enforce per-category |

---

## 4. Decision

**Option C: Composite Signal Detection with Self-Calibrating Thresholds.**

Current 6-rule composite signal detection with a calibration layer. Thresholds and confidence weights loaded from calibration store, updated by the self-teaching loop (ADR-001 §11). Current hardcoded values become defaults for cold start.

**Migration path:** Defaults → calibration store starts empty → system uses defaults → as outcomes accumulate, learning subsystem writes updated thresholds → signal detector reads from store, falls back to defaults if empty.

---

## 5. Authentication

```
POST https://api.santiment.net/graphql
Headers:
  Content-Type: application/json
  Authorization: Apikey <SANTIMENT_API_KEY>
```

Key stored in `core/config/ApiKeys.kt` (in `.gitignore`).

---

## 6. GraphQL API Structure

### 6.1 Core Queries

| Query | Purpose |
|-------|---------|
| `getMetric(metric: "...")` | Main query — fetch any metric |
| `allProjects` | List all supported projects |
| `projectBySlug(slug: "...")` | Project details |
| `topHoldersPercentOfTotalSupply(...)` | Large holder concentration |

### 6.2 Subfields for `getMetric`

| Subfield | Use |
|----------|-----|
| `timeseriesData` | Primary — historical and current data |
| `aggregatedTimeseriesData` | Quick checks, screeners |
| `histogramData` | Supply distribution analysis |
| `metadata` | Initialization, validation |

### 6.3 Intervals

| Interval | Notation | Min Plan |
|----------|----------|----------|
| 5 minutes | `5m` | Business Max |
| 1 hour | `1h` | Business Max |
| 8 hours | `8h` | Business Max |
| 1 day | `1d` | Free |
| 1 week | `1w` | Free |

Primary intervals for our strategy: `1h` and `1d`.

---

## 7. Metrics Catalog (43 metrics, 10 categories)

### 7.1 On-Chain Activity

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `daily_active_addresses` | Unique active addresses/day | DAA↑ + price stable = bullish divergence | `1d` |
| `transaction_volume` | Total on-chain transfer volume | Analyzed with other metrics | `1d` |
| `velocity` | Times each token changed hands | High = speculation, Low = HODL | `1d` |

### 7.2 Exchange Flow

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `exchange_inflow` | Tokens sent to exchanges | Spike = sell pressure (bearish) | `1h`, `1d` |
| `exchange_outflow` | Tokens withdrawn from exchanges | Large outflow = accumulation (bullish) | `1h`, `1d` |
| `exchange_balance` | Total balance on exchanges | Declining = long-term accumulation | `1d` |
| `exchange_inflow_per_exchange` | Per-exchange flow breakdown | Track Bybit specifically | `1d` |
| `exchange_outflow_per_exchange` | Per-exchange outflow | Track where accumulation happens | `1d` |

### 7.3 Whale Activity

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `whale_transaction_count` | Transactions > $100K | Combined with flow direction | `1h`, `1d` |
| `topHoldersPercentOfTotalSupply` | Top-N holder concentration | Rising = accumulation | `1d` |

### 7.4 Valuation

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `mvrv_usd` | Market Value / Realized Value | >3.5 overbought, <1.0 undervalued (BTC thresholds; altcoins differ) | `1d` |
| `mvrv_usd_intraday` | MVRV with hourly updates | More responsive | `1h` |
| `nvt_ratio` | Network Value / Transactions | High = overvalued vs usage | `1d` |

### 7.5 Supply & Profitability

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `percent_of_total_supply_on_exchanges` | % supply on exchanges | Declining correlates with price increases | `1d` |
| `supply_in_profit` | % supply currently in profit | >95% euphoria, <50% capitulation | `1d` |
| `network_realized_profit_loss` | Avg P&L of moved coins | Large loss = capitulation bottom | `1d` |

### 7.6 Token Age & Dormancy

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `age_consumed` | Coin-days destroyed | Spikes precede major moves | `1d` |
| `dormant_circulation_365d` | Year+ dormant coins moved | OG/institutional activity | `1d` |
| `mean_coin_age` | Average coin age | Dropping = "hot" market | `1d` |

### 7.7 Social Metrics

Santiment parses 3M+ messages/month from Telegram, Twitter, Reddit, BitcoinTalk, Discord, 4chan.

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `social_volume_total` | Mentions across platforms | Spike + price↑ = FOMO top | `1h`, `1d` |
| `social_dominance_total` | Share of crypto discussion | >2x avg = heightened interest | `1d` |
| `sentiment_volume_consumed_total` | Positive minus negative mentions | Crowd sentiment direction | `1h`, `1d` |
| `weighted_sentiment_total` | Volume-weighted sentiment | Best sentiment metric (contrarian signals) | `1h`, `1d` |

### 7.8 Development Activity

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `dev_activity` | Filtered GitHub events | Decline = red flag | `1d` |
| `dev_activity_contributors_count` | Unique contributors | More reliable than commit count | `1d`, `1w` |

### 7.9 Derivatives

| Metric | What | Signal | Interval |
|--------|------|--------|----------|
| `funding_rate_busd` | Futures funding rate | Extreme positive = longs overheated | `8h` |
| `open_interest` | Total open futures positions | OI↑ + price↑ = strong trend | `5m`, `1h` |

### 7.10 Holder Distribution

Key groups tracked: `holders_distribution_100_to_1000` (whales), `holders_distribution_1000_to_10000` (large whales), `holders_distribution_10000_to_100000` (mega-whales/institutions), and select retail groups.

**Metric pruning rule:** If a metric category does not improve signal quality after 90 days of tracking, it should be removed to reduce API cost and noise. The signal set should not only grow.

---

## 8. Tracked Assets

### 8.1 Tier 1 — Always Tracked (complete metrics)

| Slug | Ticker | Rationale |
|------|--------|-----------|
| `bitcoin` | BTC | Market foundation |
| `ethereum` | ETH | DeFi/L2 ecosystem |

### 8.2 Tier 2 — Active Tracking (primary metrics, no holder distribution)

| Slug | Ticker |
|------|--------|
| `solana` | SOL |
| `binancecoin` | BNB |
| `ripple` | XRP |
| `cardano` | ADA |
| `avalanche` | AVAX |
| `chainlink` | LINK |

### 8.3 Tier 3 — Monitoring (social + price only)

Dynamic list from top-20 by market cap, excluding already tracked. Updated weekly via `allProjectsByFunction`.

### 8.4 Dynamic Promotion/Demotion

- If `social_dominance` or `whale_transaction_count` spikes sharply for Tier 3 → auto-promote to Tier 2 for 48h.
- Self-teaching loop can recommend demotion of consistently low-signal assets.

---

## 9. Polling Strategy & API Budget

### 9.1 Limits

- 80,000 API calls/month ≈ 2,666/day ≈ 111/hour
- 4,000 calls/minute (burst)

### 9.2 Batching

One HTTP request counts as one API call even with multiple metrics:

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
}
```

### 9.3 Budget with Batching

| Frequency | Requests/day |
|-----------|-------------|
| Hourly (exchange flow + derivatives + social) | 240 |
| Every 4h (whale + valuation + on-chain + supply) | 60 |
| Daily (age + dev + distribution) | 15 |
| **Total** | **~315** |

**88% budget remaining** for deep analysis, backtesting, retries.

---

## 10. Composite Signal Detection

### 10.1 Signal Rules (6 implemented)

**Rule 1: Whale Accumulation** → LONG
```
exchange_outflow > 2σ AND whale_tx > 1.5σ AND exchange_balance declining 3+ days
Default confidence: 0.85 (all conditions) / 0.70 (partial)
```

**Rule 2: Distribution / Smart Money Exit** → SHORT
```
exchange_inflow > 2σ AND age_consumed > 3σ AND mvrv > 2.5
Default confidence: 0.85 / 0.70
```

**Rule 3: FOMO Top** → SHORT
```
social_volume > 3σ AND weighted_sentiment > 0.8 AND funding_rate > 0.05% AND mvrv > 2.0
Default confidence: 0.70
```

**Rule 4: Capitulation Bottom** → LONG
```
realized_profit_loss < -2σ AND supply_in_profit < 55% AND sentiment < -0.5 AND outflow > mean
Default confidence: 0.70
```

**Rule 5: Derivative Squeeze** → LONG
```
funding_rate < -0.03% AND open_interest rising AND exchange_balance declining
Default confidence: 0.60
```

**Rule 6: Healthy Trend Continuation** → LONG
```
DAA trending up (7d MA > 30d MA) AND dev_activity stable AND 1.0 < mvrv < 2.5 AND balance declining
Default confidence: 0.60
```

### 10.2 Self-Calibration

All sigma thresholds and confidence scores above are **initial defaults**. The calibration store tracks:

| Per Signal Rule | Tracked |
|---|---|
| Hit rate (% profitable decisions) | Rolling 90-day window |
| Average P&L per signal | Risk-adjusted |
| False positive rate | Signals that triggered but were wrong |
| Regime correlation | Which market regimes each signal works best in |

Calibration updates run **daily** during the learning batch. Changes bounded: max ±0.15 from default per cycle.

**Fallback if calibration store unavailable:** System uses frozen defaults with no self-adjustment. If calibration remains unavailable beyond Phase 3, operate with reduced asset scope (Tier 1 only) in advisory-only mode.

---

## 11. Caching Strategy

| Data | TTL | Rationale |
|------|-----|-----------|
| `5m` interval | 4 min | Near real-time |
| `1h` interval | 55 min | Updates hourly |
| `8h` interval | 7 hours | Updates every 8h |
| `1d` interval | 23 hours | Updates daily |
| `1w` interval | 6 days | Updates weekly |
| Metadata | 24 hours | Rarely changes |
| Statistical baselines (mean, σ) | 4 hours | Recalculated from history |

In-memory cache with PostgreSQL persistence for cold start. `getOrStale()` method enables graceful degradation.

---

## 12. Error Handling & Resilience

### 12.1 Retry Strategy

| Error | Strategy |
|-------|----------|
| HTTP 429 (rate limit) | Exponential backoff: 1s, 2s, 4s, max 3 retries |
| HTTP 5xx | Retry 3x with backoff, then skip |
| Network timeout (>10s) | Retry 2x, then skip |
| GraphQL errors | Log, don't retry |
| Empty data | Log warning, use last known value |

### 12.2 Circuit Breaker

Per metric/slug key. Opens after 5 consecutive failures. 30-minute cooldown. Automatic recovery.

### 12.3 Graceful Degradation

If Santiment API completely unavailable:
- Continue with Bybit data (price/volume)
- Use last known metric values (marked "stale")
- Raise confidence threshold for decisions (0.8 instead of 0.6)
- Log degraded mode

---

## 13. Risks

| Risk | Impact | Mitigation |
|------|--------|------------|
| Santiment API outage | Medium | Circuit breaker, stale data fallback, raised thresholds |
| Rate limit exceeded | Low | Batching keeps usage at ~315/day vs 2,666 limit |
| Metric methodology change (vendor drift) | Medium | Monitor for unexpected value distributions; alert if metric statistics shift >3σ from historical baseline without market explanation |
| Timestamp misalignment across categories | Medium | Each metric declares freshness/lag; composites only combine metrics with compatible decision horizons |
| Calibration insufficient data | Medium | Frozen defaults until 50+ outcomes per signal rule |
| Low-value metrics consume budget | Low | 90-day pruning rule; remove metrics without demonstrated predictive lift |

---

## 14. Implementation Status

| Component | Status |
|-----------|--------|
| GraphQL client with retry/backoff | ✅ Implemented |
| Query builder with batching | ✅ Implemented |
| Circuit breaker | ✅ Implemented |
| Metric registry (43 metrics, 8 assets) | ✅ Implemented |
| Metric poller (3 frequencies) | ✅ Implemented |
| In-memory cache with TTL | ✅ Implemented |
| Statistics calculator (mean, σ, anomaly) | ✅ Implemented |
| Composite signal detector (6 rules) | ✅ Implemented |
| DataCollector interface impl | ✅ Implemented |
| Koin DI module | ✅ Implemented |
| Calibration store integration | 🔲 Planned (Phase 3) |
| Dynamic asset promotion/demotion | 🔲 Planned |
| Metric pruning automation | 🔲 Planned |

---

## 15. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Calculate `mvrv_usd_z_score` ourselves or fetch separately? | Open |
| 2 | Which altcoins to add to Tier 2 by default? | Open |
| 3 | Calibrate σ thresholds on historical data before launch? | Open — recommended |
| 4 | Use `allProjectsByFunction` for automatic screening? | Open |
| 5 | Track specific whale wallets via `historicalBalance`? | Open |
| 6 | Optimal calibration window (30d, 90d, 180d)? | Open — start with 90d |
| 7 | Pruning threshold: what % predictive lift justifies keeping a metric? | Open |

<!-- nudev: v1.0.21 | skill: adr | model: claude-opus-4-6 -->
