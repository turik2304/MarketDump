---
status: draft
date: 2026-03-27
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-004: Telegram Channel Monitoring via TDLib for News and Whale Alert Signals

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

## 1. Context

Telegram is the primary channel for the crypto community. Market-critical news (regulatory decisions, hacks, listings, macroeconomic events) often appears here **before** mainstream media. We need automatic collection and AI analysis of posts from curated channels to generate trading signals.

**References:**
- TDLib: https://core.telegram.org/tdlib
- td-ktx: https://tdlibx.github.io/td-ktx/docs/libtd-ktx
- TDLib API: https://core.telegram.org/tdlib/docs
- Telegram API Terms: https://core.telegram.org/api/terms

**Cost of inaction:** Without news monitoring, the system cannot react to macro events, whale movements, or exchange announcements. These events cause sudden price moves that pure metric analysis misses.

---

## 2. Decision Drivers

1. **Read access to public channels** — Bot API cannot read channels without admin rights. TDLib is the only option for subscribing to arbitrary public channels.
2. **Two-stage AI filtering** — Cheap fast filter (GPT-5.2) + expensive deep analysis (Claude) to control costs.
3. **Adversarial data awareness** — Channels can be manipulated, coordinated, or used for pump-and-dump schemes. Multi-source verification required.
4. **Channel quality tracking** — Auto-disable channels with low signal-to-noise ratio.
5. **Deduplication** — Same news forwarded across channels should not generate multiple signals.
6. **Cost control** — ~100-300 messages/day must be filtered to ~20-50 relevant, with most using cheap AI.

---

## 3. Options Considered

### Option A: Telegram Bot API

Simple HTTP API. Bot must be admin of each channel to read messages. Cannot subscribe to arbitrary public channels.

### Option B: TDLib via td-ktx (Kotlin Coroutines Wrapper)

Full Telegram client API. Subscribe to any public channel. `searchPublicChat` → `joinChat` → `getChatHistory` + real-time `updateNewMessage`.

### Option C: Third-Party Scraping Services

Delegated channel monitoring to external service. No Telegram API management but adds dependency and cost.

### Comparison

| Driver | A: Bot API | B: TDLib | C: Scraping Service |
|---|---|---|---|
| Public channel access | Only if admin | Any public channel | Depends on service |
| AI filtering | Same | Same | May include |
| Adversarial awareness | Same | Same | Less control |
| Channel quality | Same | Same | Less control |
| Deduplication | Same | Same | May include |
| Cost | Free | Free (dedicated account) | $50-200/mo |
| Complexity | Simple | Medium | Low |
| Account ban risk | None | Medium | None |

---

## 4. Decision

**Option B: TDLib through td-ktx.**

**Why:** Bot API cannot read channels without admin rights — dealbreaker for monitoring 20-50 public channels. TDLib is the only option that provides full access to public channel content with native Kotlin coroutines support.

---

## 5. TDLib Setup

### 5.1 Credentials

Obtain `api_id` and `api_hash` from https://my.telegram.org. Use a **dedicated Telegram account** (separate phone number) — not personal, to protect against ban risk.

Stored in `core/config/ApiKeys.kt` (in `.gitignore`):

```kotlin
object ApiKeys {
    const val TELEGRAM_API_ID = 12345678
    const val TELEGRAM_API_HASH = "..."
    const val TELEGRAM_PHONE_NUMBER = "+7..."
}
```

### 5.2 Session Persistence

TDLib persists session in `./data/tdlib`. After initial SMS auth, subsequent runs don't require re-authentication (~6 months validity).

### 5.3 Channel Subscription

```kotlin
// Find and join channel
val chat = telegramFlow.send(TdApi.SearchPublicChat(username))
telegramFlow.send(TdApi.JoinChat(chat.id))

// Real-time new messages via Flow
telegramFlow.updates()
    .filterIsInstance<TdApi.UpdateNewMessage>()
    .filter { it.message.chatId in monitoredChannelIds }
```

---

## 6. Channel Categories

### 6.1 Whale Alerts (P0 — react within minutes)

| Channel | Username | Value |
|---------|----------|-------|
| Whale Alert | `@whale_alert_io` | >$1M transaction alerts |
| Lookonchain | `@lookonchain` | Contextual whale analysis |
| Spot On Chain | `@spotonchain` | Institutional flow tracking |

### 6.2 Exchange Announcements (P0)

| Channel | Username | Value |
|---------|----------|-------|
| Bybit Announcements | `@Bybit_Announcements` | Listings, delistings, maintenance |
| Binance Announcements | `@binaborka` | Largest exchange, listings move prices |

### 6.3 Macro & Geopolitics (P1 — react within hours)

| Channel | Username | Value |
|---------|----------|-------|
| The Block | `@TheBlock__` | Crypto regulation |
| Wu Blockchain | `@WuBlockchain` | Asia crypto news |
| CoinDesk | `@CoinDesk` | General market context |
| Macro channels | To be identified | Fed rates, CPI, GDP |

### 6.4 Analyst Opinions (P2 — informational)

5-10 curated individual analyst channels. To be identified through manual curation.

### 6.5 Summary

| Category | Count | Posts/day | Priority | Latency |
|----------|-------|-----------|----------|---------|
| Whale Alerts | 3-5 | 50-200 | P0 | < 10 sec |
| Exchange Announcements | 2-3 | 1-5 | P0 | < 30 sec |
| Macro & Geopolitics | 3-5 | 10-30 | P1 | < 1 min |
| Crypto News | 5-10 | 20-50 | P1 | < 5 min |
| Analyst Opinions | 5-10 | 5-20 | P2 | < 15 min |
| **Total** | **20-35** | **~100-300** | | |

---

## 7. Message Processing

### 7.1 Text Extraction

Extract text from: `MessageText`, `MessagePhoto` (caption), `MessageVideo` (caption), `MessageDocument` (caption). Ignore: polls, stickers, GIFs without caption.

### 7.2 Entity Extraction

Parse Telegram entities for: URLs, mentions, hashtags, **cashtags** (`$BTC`, `$ETH`) — direct asset binding.

### 7.3 Whale Alert Parsing

Structured format: `"1,000 #BTC (95,234,000 USD) transferred from #Binance to unknown wallet"`

Direction determined by known exchange names: `from` exchange = FROM_EXCHANGE (bullish), `to` exchange = TO_EXCHANGE (bearish).

---

## 8. AI Processing Pipeline

### 8.1 Two-Stage Processing

```
[Raw Message] → [Stage 1: Fast Filter (GPT-5.2)]
                      |
                 relevant?
                 yes → [Stage 2: Deep Analysis (Claude for P0, GPT for rest)]
                 no  → drop
```

### 8.2 Stage 1: Fast Filter

Determine: relevant for crypto trading? (yes/no), urgency (immediate/hours/days), one-line summary.

Rules:
- Whale alerts >$1M → always relevant, urgency=immediate
- Exchange listing/delisting → always relevant, urgency=immediate
- Generic shilling, opinions without data → not relevant

**Cost:** ~100-300 messages/day × ~200 tokens × $1.75/1M = **~$0.05-0.10/day**

### 8.3 Stage 2: Deep Analysis

For relevant messages: sentiment, affected assets, impact magnitude, time horizon, confidence, recommended action, reasoning.

**Cost:** ~20-50 relevant/day → **~$1-3/day** (GPT), **~$5-15/day** (Claude for critical)

**Optimization:** Claude for P0 channels only (whale alerts, exchange announcements). Everything else uses GPT-5.2.

### 8.4 Adversarial Data Handling

- Never act on single-channel signals — require corroboration from Santiment metrics or second channel
- Track channel credibility score based on signal accuracy over time
- Auto-disable channels with >3 false positives in 7 days
- Coordinated pump detection: if multiple low-credibility channels suddenly mention same altcoin → flag as suspicious

---

## 9. Composite Signals

### 9.1 Whale Dump Incoming

```
Whale Alert: >$10M moved TO exchange
AND Santiment exchange_inflow spike (ADR-002)
AND Multiple alerts within 1 hour
→ BEARISH (high confidence): tighten stops, reduce exposure
```

### 9.2 Exchange Listing Pump

```
Bybit/Binance announces new listing
AND Coin market cap < $1B
AND Listing is for derivatives
→ BULLISH for that coin (medium confidence): small long, 1-day horizon
```

### 9.3 Macro Risk-Off

```
Fed rate hike OR geopolitical escalation OR CPI > expected
→ BEARISH all crypto (medium-high): reduce exposure, tighten stops
Correlate with Santiment social_volume spike for confirmation
```

### 9.4 Regulatory Positive

```
ETF approval OR crypto-friendly regulation OR institutional adoption
→ BULLISH (medium): watch for Santiment whale accumulation confirmation
```

---

## 10. Rate Limiting & Anti-Ban

### 10.1 TDLib Limits

| Action | Limit | Our Usage |
|--------|-------|-----------|
| Join channels | ~20/day (new account) | Once during setup |
| Receiving updates | Unlimited (push) | Primary mode |
| getChatHistory | Auto-throttled by TDLib | Startup only, 50 msgs/channel |

### 10.2 Anti-Ban Rules

- **Dedicated account** (not personal)
- **Gradual onboarding** — 5-10 channels/day, not all at once
- **Read-only** — never send messages
- **Request delays** — 2-5 sec between `getChatHistory` calls
- **Respect FloodWait** — if Telegram returns 420, wait the specified seconds
- **Use official TDLib** — not custom MTProto client

---

## 11. Channel Curation

### 11.1 Adding a Channel

1. Manually evaluate last 50 posts (quality, speed, signal-to-noise)
2. Add with `enabled=false`, run trial for 7 days
3. If >20% relevant messages → enable

### 11.2 Removing a Channel

- <5% relevant messages over 30 days → disable
- Consistently wrong AI signals → disable
- Starts shilling → disable immediately

### 11.3 Quality Metrics

Track per channel: `relevanceRate`, `signalAccuracy`, `averageLatency` vs other sources, `lastActiveAt`.

---

## 12. Storage

```sql
-- Raw messages (audit/replay)
telegram_messages (id, channel, category, message_id, timestamp, raw_text, entities, whale_data)

-- AI analysis
telegram_analysis (id, is_relevant, urgency, summary, deep_analysis, ai_provider, cost_usd)

-- Channel config
telegram_channels (username, chat_id, category, priority, enabled, quality_metrics)
```

**Retention:** Relevant messages 1 year, irrelevant 30 days, channel stats indefinite.

---

## 13. Estimated Costs

| Component | Cost/month |
|-----------|-----------|
| Telegram (TDLib) | $0 |
| SIM card (dedicated) | ~$5 |
| AI Stage 1 (GPT, all messages) | ~$1.50-3.00 |
| AI Stage 2 (GPT, relevant) | ~$30-90 |
| AI Stage 2 (Claude, P0 only) | ~$60-150 |
| **Total** | **~$90-240/mo** |

---

## 14. Consequences

**Positive:**
- Access to breaking news before mainstream media
- Structured whale alert parsing provides immediate actionable signals
- Two-stage AI filtering keeps costs manageable
- Channel quality tracking improves signal-to-noise over time

**Negative / Risks:**
- Account ban (mitigated: dedicated account, natural behavior, backup number)
- Channel became private/closed (mitigated: availability monitoring, fallback channels)
- Fake news / manipulation (mitigated: multi-source verification, credibility scoring)
- TDLib session expiry (mitigated: auto-detect, alert for re-auth)

**Fallback:** If Telegram unavailable, system continues with Santiment social metrics (covers social data at aggregate level). News signals are P1, not P0 — system can function without them.

**Testing:**
- Integration tests with test channels
- Whale alert parser unit tests
- AI pipeline tests with known message samples
- Paper trading validates signal quality

---

## 15. Implementation Status

| Component | Status |
|-----------|--------|
| All components | 🔲 Deferred — never built; no `:telegram` module in `settings.gradle.kts`. Off the current roadmap (the system runs on Santiment + Bybit + AI consensus without a Telegram feed); revisit only if a news / whale-alert signal is prioritized. |

---

## 16. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Specific channels for macro/geopolitics? | Open — needs research |
| 2 | Parse images (OCR) for chart screenshots? | Lean: no in MVP |
| 3 | Forwarded message deduplication? | Open — yes, needed |
| 4 | Handle edited messages (`updateMessageEdited`)? | Open |
| 5 | Backup Telegram account? | Lean: yes, keep spare |
| 6 | Telegram Premium for increased limits? | Open |
| 7 | Optimal channel count (data vs noise tradeoff)? | Open — start with 20, calibrate |

<!-- nudev: v1.0.21 | skill: adr | model: claude-opus-4-6 | revised 2026-06-04 by claude-opus-4-8: marked deferred (never built) -->

---

## Addendum (2026-07-28, Loop 38)

**Implementation-status note (dated; history above unmodified):** §5.1 says Telegram credentials live in `ApiKeys`. The integration was never built, and the unused `ApiKeys.TELEGRAM_API_ID`/`TELEGRAM_API_HASH`/`TELEGRAM_PHONE_NUMBER` getters were removed in the Loop-38 dead-code cleanup. A future implementation must reintroduce credential plumbing (`DataSource.TELEGRAM` remains a live enum member for `market_events` labeling).
