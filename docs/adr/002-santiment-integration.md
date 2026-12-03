---
status: accepted
date: 2026-04-04
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-002: Santiment GraphQL Integration — Self-Calibrating Signal Detection (41 Metrics)

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

> **Addendum 2026-07-13 (operator-verified):** the ACTIVE subscription is **Sanbase Max ($249/mo,
> 80K API calls/mo)** — not the "Business Max ($399/mo)" stated in §1 below (historical text left
> as written; AppConfig's quota defaults were correct all along). The §2 kill-test ("Sharpe +0.2
> vs price/volume baseline within 90 days", deadline ≈ 2026-07-03) **expired UNMET** — Loops 35/36
> measured the fully-enriched committee ≈ a price-only 4h-slope rule (improvement ≈ 0). Consequence
> path per ledger §"Santiment / AI-consensus challenge" (2026-07-11): `MARKETDUMP_SANTIMENT_ENABLED`
> gate shipped dark; cancellation decision point = Flip-1 + 1wk healthy (verify the renewal date
> then). Status stays *accepted* as the historical record of what was built.

## 1. Context

Santiment is the primary source of on-chain, social, and development data for MarketDump. We use **Business Max ($399/mo)** for real-time access. This is a greenfield implementation — the previous code was deleted to rebuild from scratch against the updated core module (ADR-001).

The module implements `DataCollector` from core, fetches 41 metrics via GraphQL batching, detects composite signals, and feeds calibration data to the self-teaching loop via `SignalCalibrationRepository`.

**References:**
- API: `https://api.santiment.net/graphql`
- GraphiQL: https://api.santiment.net/graphiql
- Docs: https://academy.santiment.net/sanapi
- Metrics: https://academy.santiment.net/metrics

**Cost of inaction:** Without on-chain data, the system relies solely on price action — no differentiation from retail traders. On-chain metrics are leading indicators that price charts miss.

**Cost of premature dependence:** Paying $399/mo and adding governance complexity before proving incremental edge. Paper trading addresses this — if Santiment doesn't improve Sharpe ratio by >0.2 vs price/volume baseline after 90 days, downgrade to Tier 1 only or cancel.

**Signal criticality:** Santiment signals are **advisory/weighting** for the decision engine, not a hard gate. The system can trade without Santiment data (with raised confidence thresholds per `AppConfig.degradedModeMinConfidence`).

---

## 2. Decision Drivers

1. **Real-time data access** — 30-day lag on cheaper plans is unusable. Business Max required.
2. **API budget efficiency** — 80K calls/month. Batching target: ~315/day. Budget alert at 70% monthly usage. No dynamic promotion beyond 12 assets.
3. **Signal quality over quantity** — Composite signals over individual metric noise.
4. **Self-calibrating confidence** — Thresholds from `SignalCalibrationRepository`, bounded ±0.15/cycle. Frozen-policy below 50 outcomes.
5. **Core interface compliance** — Implement `DataCollector`, emit `MarketEvent`, use core enums.
6. **Graceful degradation** — Explicit behaviors for total outage, partial failure, staleness, and coverage loss.
7. **Dynamic asset tracking** — Tier promotion/demotion with budget ceiling (max 12 tracked assets).
8. **Temporal alignment** — Per-category freshness/lag. Max staleness = 2x normal polling interval.
9. **Module-level retention** — Santiment must improve Sharpe >0.2 vs baseline after 90 days or downgrade/cancel.

---

## 3. Options Considered

### Option A: Raw Metric Forwarding
Fetch metrics, forward as `MarketEvent.OnChainMetric`. No signal logic — let AI interpret.

### Option B: Composite Signals with Hardcoded Thresholds
Rule-based detection with fixed sigma thresholds. Simple but doesn't learn.

### Option C: Composite Signals with Self-Calibrating Thresholds
Same rules, thresholds from `SignalCalibrationRepository`. Learning loop updates calibration. Frozen-policy mode for cold start.

### Comparison

| Driver | A: Raw | B: Hardcoded | C: Self-Calibrating |
|---|---|---|---|
| Signal quality | LLM-dependent, inconsistent | Good but static, may drift | Adapts to market conditions |
| Self-calibrating | No | No | Yes — bounded, governed |
| Core compliance | Partial (no calibration) | Partial | Full |
| Governance burden | Lowest | Low | Medium — calibration monitoring |
| Fallback simplicity | Simplest — just stop | Simple — stop signals | Medium — defaults fallback |
| Cost control | Same | Same | Same budget, more governance |
| Time to first results | Fastest | Fast | Same — defaults used initially |

---

## 4. Decision

**Option C: Self-Calibrating Composite Signal Detection.**

Staged rollout: start with frozen defaults (identical to Option B behavior). Calibration activates only after 50+ outcomes accumulate. This gives Option B's simplicity during paper trading while building toward Option C's adaptability.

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

## 6. Module Structure (Greenfield)

```
santiment/src/main/kotlin/com/marketdump/santiment/
├── SantimentCollectorImpl.kt          — implements DataCollector
├── client/
│   ├── SantimentGraphQlClient.kt      — HTTP client, retry, backoff
│   ├── SantimentQueryBuilder.kt       — GraphQL batching
│   ├── SantimentResponses.kt          — Response DTOs
│   └── CircuitBreaker.kt             — Per-key, 5 failures → 30min cooldown
├── metric/
│   ├── MetricRegistry.kt             — 43 metrics, 8 assets, 3 frequencies
│   ├── MetricPoller.kt               — Coroutine scheduler per frequency tier
│   ├── MetricCache.kt                — In-memory TTL cache
│   └── StatisticsCalculator.kt       — Rolling mean, σ, anomaly detection
├── signal/
│   ├── SantimentSignal.kt            — Internal signal models
│   └── CompositeSignalDetector.kt    — 6 rules + calibration store
└── di/
    └── SantimentModule.kt            — Koin bindings
```

### Core Integration Points

| Core Type | Usage |
|---|---|
| `DataCollector` | `SantimentCollectorImpl` implements this |
| `MarketEvent.OnChainMetric` | Emitted for raw metric data |
| `MarketEvent.SocialMetric` | Emitted for social metrics |
| `SignalCalibrationRepository` | Read thresholds on startup, write calibration updates |
| `SignalCalibrationEntry` | Per-rule calibration state |
| `FallbackTrigger.DATA_SOURCE_UNAVAILABLE` | Activated on API failure via `RiskManager` |
| `MarketRegime` | Regime tag on signals for regime-aware calibration |
| `TradingSignal.signalType` | Rule ID string (e.g., "WHALE_ACCUMULATION") |

### Signal Traceability

Each emitted composite signal carries: rule ID, calibration version (base + adjusted confidence at emission time), triggering metric snapshots with timestamps. This enables post-hoc analysis of how much Santiment influenced each decision.

---

## 7. Metrics Catalog (43 metrics, 10 categories)

### 7.1 On-Chain Activity (interval: `1d`)
`daily_active_addresses`, `transaction_volume`, `velocity`

### 7.2 Exchange Flow (interval: `1h`, `1d`)
`exchange_inflow`, `exchange_outflow`, `exchange_balance`, `exchange_inflow_per_exchange`, `exchange_outflow_per_exchange`

### 7.3 Whale Activity (interval: `1h`, `1d`)
`whale_transaction_count`, `topHoldersPercentOfTotalSupply`

### 7.4 Valuation (interval: `1d`, `1h`)
`mvrv_usd`, `mvrv_usd_intraday`, `nvt_ratio`

### 7.5 Supply & Profitability (interval: `1d`)
`percent_of_total_supply_on_exchanges`, `supply_in_profit`, `network_realized_profit_loss`

### 7.6 Token Age & Dormancy (interval: `1d`)
`age_consumed`, `dormant_circulation_365d`, `mean_coin_age`

### 7.7 Social (interval: `1h`, `1d`)
`social_volume_total`, `social_dominance_total`, `sentiment_volume_consumed_total`, `weighted_sentiment_total`

### 7.8 Development (interval: `1d`, `1w`)
`dev_activity`, `dev_activity_contributors_count`

### 7.9 Derivatives (interval: `8h`, `5m`/`1h`)
`funding_rate_busd`, `open_interest`

### 7.10 Holder Distribution (interval: `1d`)
Key groups: `100_to_1000`, `1000_to_10000`, `10000_to_100000`, and select retail groups.

### Metric Pruning

- **Standard metrics:** If a category doesn't improve signal quality after 90 days of tracking, remove it.
- **Tail-risk metrics** (age_consumed, dormant_circulation, network_realized_profit_loss): Exempt from 90-day pruning — reviewed annually. These fire rarely but are high-value during market dislocations.

---

## 8. Tracked Assets

### Tier 1 — Complete metrics
| Slug | Ticker |
|------|--------|
| `bitcoin` | BTC |
| `ethereum` | ETH |

### Tier 2 — Primary metrics (no holder distribution)
`solana`, `binancecoin`, `ripple`, `cardano`, `avalanche`, `chainlink`

### Dynamic Promotion
Social dominance or whale_tx spike → auto-promote for 48h. Max 12 tracked assets total (budget ceiling). Self-teaching can recommend demotion.

---

## 9. Polling & API Budget

**Limits:** 80K calls/month ≈ 2,666/day. 4K calls/min burst.

| Frequency | Requests/day |
|-----------|-------------|
| Hourly (exchange flow + derivatives + social) | 240 |
| Every 4h (whale + valuation + on-chain + supply) | 60 |
| Daily (age + dev + distribution) | 15 |
| **Total** | **~315** |

88% buffer. Alert at 70% monthly usage (56K calls).

---

## 10. Composite Signal Detection

### 10.1 Rules (6)

| # | Name | Direction | Key Conditions | Default Confidence |
|---|------|-----------|---------------|-------------------|
| 1 | Whale Accumulation | LONG | outflow>2σ + whale_tx>1.5σ + balance↓ 3d | 0.85/0.70 |
| 2 | Distribution Exit | SHORT | inflow>2σ + age_consumed>3σ + MVRV>2.5 | 0.85/0.70 |
| 3 | FOMO Top | SHORT | social>3σ + sentiment>0.8 + funding>0.05% + MVRV>2.0 | 0.70 |
| 4 | Capitulation Bottom | LONG | losses<-2σ + profit<55% + sentiment<-0.5 + outflow>mean | 0.70 |
| 5 | Derivative Squeeze | LONG | funding<-0.03% + OI↑ + balance↓ | 0.60 |
| 6 | Healthy Trend | LONG | DAA↑ + dev stable + 1.0<MVRV<2.5 + balance↓ | 0.60 |

**Cross-asset note:** MVRV thresholds differ by asset. BTC >3.5 is overbought; altcoin thresholds are typically lower. Calibration per-asset addresses this.

**Rule overlap:** Deduplication window (1h) prevents counting overlapping signals (e.g., Whale Accumulation + Healthy Trend on same conditions) as independent evidence.

### 10.2 Calibration

Thresholds loaded from `SignalCalibrationRepository` on startup. Defaults for cold start:

```kotlin
val calibration = calibrationRepo.findBySignalType("WHALE_ACCUMULATION")
    ?: SignalCalibrationEntry(
        signalType = "WHALE_ACCUMULATION",
        baseConfidence = 0.85,
        adjustedConfidence = 0.85,
        hitRate = 0.0,
        sampleCount = 0,
        lastUpdatedAt = Clock.System.now()
    )
```

- Updates: daily batch, bounded ±0.15/cycle, rolling 90-day window
- Frozen-policy: if `sampleCount < 50`, use `baseConfidence` only
- Regime-aware: if regime-specific samples < 20, fall back to global (regime-agnostic) calibration
- Rule changes require ADR amendment

### 10.3 Rule Governance

Rules are versioned. Changes to rule definitions (adding/removing/modifying rules) require an ADR amendment. Threshold calibration is automatic and bounded; rule logic changes are manual and reviewed.

---

## 11. Caching

| Data | TTL |
|------|-----|
| `5m` interval | 4 min |
| `1h` interval | 55 min |
| `8h` interval | 7 hours |
| `1d` interval | 23 hours |
| `1w` interval | 6 days |
| Metadata | 24 hours |
| Statistical baselines | 4 hours |

In-memory + PostgreSQL persistence for cold start.

---

## 12. Error Handling & Degradation

### 12.1 Retry
| Error | Strategy |
|-------|----------|
| HTTP 429 | Backoff: 1s, 2s, 4s, max 3 retries |
| HTTP 5xx | 3x backoff, then skip |
| Timeout (>10s) | 2x retry |
| GraphQL errors | Log, don't retry |
| Empty data | Use last known value |

### 12.2 Circuit Breaker
Per metric/slug. 5 failures → open 30 minutes → auto-recover.

### 12.3 Degradation Behaviors

| Condition | Behavior |
|-----------|----------|
| **Total outage** (3+ consecutive failed poll cycles) | Stop emitting signals. Activate `FallbackTrigger.DATA_SOURCE_UNAVAILABLE` via `RiskManager`. |
| **Partial outage** (some metric categories fail) | Disable affected composite rules. Remaining rules operate normally. |
| **Staleness** (data older than 2x normal interval) | Mark stale. Raise confidence threshold to `AppConfig.degradedModeMinConfidence` (0.8). |
| **Coverage loss** (asset loses required metrics) | Auto-demote asset. Disable Santiment-dependent trades for that asset. |
| **Calibration unavailable** | Use frozen defaults for all assets. Signal generation continues. |
| **Budget pressure** (projected >70% monthly usage) | Reduce polling frequency. Alert operator. |

---

## 13. Risks

| Risk | Mitigation |
|------|------------|
| Santiment API outage | Circuit breaker, stale fallback, `FallbackTrigger` |
| Vendor methodology drift | Monitor metric statistics for >3σ unexplained shift. Alert operator for review. |
| Historical restatement | Calibration uses rolling window — old restated data ages out |
| Calibration insufficient data | Frozen defaults until 50+ outcomes |
| Regime sample sparsity | Fall back to global defaults when regime-specific < 20 |
| Cross-asset threshold leakage | Per-asset calibration. BTC thresholds ≠ altcoin thresholds |
| Composite rule overlap | 1h deduplication window |
| Metric pruning kills rare-event protection | Tail-risk metrics exempt, reviewed annually |
| Promotion churn | Max 12 assets ceiling, 48h promotion window |

---

## 14. Implementation Status

| Component | Status |
|-----------|--------|
| `build.gradle.kts` | ✅ Implemented |
| `SantimentGraphQlClient` | ✅ Implemented |
| `SantimentQueryBuilder` | ✅ Implemented |
| `SantimentResponses` | ✅ Implemented |
| `CircuitBreaker` | ✅ Implemented |
| `MetricRegistry` (41 metrics, 8 assets, 3 frequencies) | ✅ Implemented |
| `MetricPoller` | ✅ Implemented |
| `MetricCache` | ✅ Implemented |
| `StatisticsCalculator` | ✅ Implemented |
| `CompositeSignalDetector` (6 rules + calibration) | ✅ Implemented |
| `SantimentCollectorImpl` | ✅ Implemented |
| `SantimentModule` (Koin DI) | ✅ Implemented |
| 429 / reset-window backoff (propagated from custom queries) | ✅ Implemented (`1bcd954`/`cd97ee5`/`64fbebe`) |
| Slug bridge + monthly-quota state (CAS month latch) + quota telemetry | ✅ Implemented (`6eccd93`/`64fbebe`/`54680a7`) |
| Metric renames (deprecated → current Santiment IDs) | ✅ Implemented (`5315792`/`358e61f`) |
| Cross-frequency signal snapshot + data-driven funding thresholds | ✅ Implemented (`ab6d8e5`) |

---

## 15. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Calculate `mvrv_usd_z_score` ourselves or fetch? | Open |
| 2 | Calibrate σ thresholds on historical data before launch? | Recommended |
| 3 | Use `allProjectsByFunction` for screening? | Open |
| 4 | Track specific whale wallets via `historicalBalance`? | Open |
| 5 | Optimal calibration window (30d, 90d, 180d)? | Resolved — 90d (`AppConfig.calibrationWindowDays`); see ADR-001 §11.5.1 |
| 6 | Pruning lift threshold: what % justifies keeping a metric? | Open |
| 7 | Data licensing: confirm Santiment terms allow caching/persistence | Open |

---

## Addendum (2026-07-28, Loop 38 — flat-park cost teardown)

**Implementation-status notes (dated; history above unmodified):**
- `AppConfig.degradedModeMinConfidence` (referenced in "Signal criticality" and the staleness/outage tables above) was **never implemented** — no code ever read it; the field was removed in the Loop-38 dead-code cleanup. The degraded-mode raised-threshold behavior it describes does not exist.
- **Loop 38 supersedes the Flip-1+1wk cancellation decision point** (registered after the 2026-07-11 deepthink; the expired kill-test is recorded in the 2026-07-13 addendum context): Gate B FAILED 2026-07-27 ⇒ Flip 1 never armed. The operator decided on 2026-07-28 to disable Santiment now (`MARKETDUMP_SANTIMENT_ENABLED=false`, the clean polling gate) and cancel the $249/mo Sanbase Max subscription before its next renewal. Stored history remains; prospective proprietary Sanbase history is knowingly given up. See ledger §"Loop 38 — COST TEARDOWN → FLAT-PARK".

<!-- nudev: v1.0.22 | skill: adr | model: claude-opus-4-6 | revised 2026-06-04 by claude-opus-4-8: Santiment 429/quota/metric-rename status -->
