---
status: accepted
date: 2026-03-27
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-003: Bybit API v5 Integration for Market Data and Trade Execution

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

## 1. Context

Bybit is the exchange for real-time market data and trade execution — the "eyes and hands" of the system. Santiment provides analytics; Bybit provides current prices, order book depth, and the ability to act on decisions.

Bybit API v5 is a unified API for all products (spot, linear futures, inverse futures, options). We use linear USDT perpetual futures as the primary instrument.

**References:**
- REST API: `https://api.bybit.com`
- Demo REST: `https://api-demo.bybit.com`
- WS Public (linear): `wss://stream.bybit.com/v5/public/linear`
- WS Private: `wss://stream.bybit.com/v5/private`
- WS Demo Private: `wss://stream-demo.bybit.com/v5/private`
- Docs: https://bybit-exchange.github.io/docs/v5/intro

**Cost of inaction:** Without exchange integration, the system can analyze data but cannot act on signals. Paper trading simulation without actual exchange API interaction misses real-world execution concerns (slippage, partial fills, latency).

---

## 2. Decision Drivers

1. **Dual role: data + execution** — Single integration serves both market data collection and trade execution.
2. **Demo-first safety** — Demo environment uses real market data with virtual funds. Code path must be identical to production.
3. **Execution quality tracking** — Slippage, fill rate, and latency must be logged for the self-teaching loop.
4. **Instrument precision** — Orders must respect exchange-specific constraints (min qty, tick size, max leverage).
5. **Position reconciliation** — Internal state must match exchange state on startup and periodically.
6. **WebSocket-first for data** — Push model eliminates polling latency.
7. **Conservative leverage** — Hard limit of 3x in code, regardless of exchange max.

---

## 3. Options Considered

### Option A: REST-Only Integration

All data via REST polling, all orders via REST. Simple but high latency for market data.

### Option B: WebSocket Data + REST Execution

Market data via WebSocket (real-time push), trade execution via REST API. Private WebSocket for account updates.

### Option C: Full WebSocket (Data + Execution)

Both data and order placement via WebSocket. Lowest latency but complex error handling.

### Comparison

| Driver | A: REST-Only | B: WS Data + REST Exec | C: Full WebSocket |
|---|---|---|---|
| Dual role | Both REST | WS data, REST execution | Both WS |
| Demo-first | Same code path | Same code path | Same code path |
| Execution tracking | HTTP response | HTTP + WS updates | Async WS, complex |
| Instrument precision | Same | Same | Same |
| Reconciliation | REST polling | WS push + REST verify | WS push, complex state |
| WebSocket-first | Polling only | Real-time push | Full real-time |
| Leverage | Same | Same | Same |
| Complexity | Simplest | Moderate | Highest |
| Data latency | High | Low (real-time) | Lowest |
| Execution latency | ~50-100ms | ~50-100ms | ~10-20ms |

---

## 4. Decision

**Option B: WebSocket Data + REST Execution.**

Market data via WebSocket (real-time push for prices, order book, liquidations, tickers). Trade execution via REST API. Private WebSocket for account updates (order fills, position changes, wallet balance).

**Why:** REST execution is simpler to implement, debug, and retry. For medium-term trading (4h checks), ~50ms REST latency is irrelevant. WebSocket for data gives real-time market awareness.

---

## 5. Authentication

### 5.1 REST API

Public endpoints (market data) need no auth. Private endpoints require HMAC-SHA256:

| Header | Value |
|--------|-------|
| `X-BAPI-API-KEY` | API key |
| `X-BAPI-TIMESTAMP` | Current ms timestamp |
| `X-BAPI-SIGN` | HMAC-SHA256 signature |
| `X-BAPI-RECV-WINDOW` | Request validity window (default 5000ms) |

```
signaturePayload = timestamp + apiKey + recvWindow + queryString|body
signature = HMAC-SHA256(signaturePayload, secretKey).toHex()
```

**`X-BAPI-TIMESTAMP` is synced to Bybit server time** — each REST attempt signs with the server-clock-adjusted timestamp (`6d4aeed`) and signing is re-done per retry attempt (`cd97ee5`), eliminating `10002` clock-skew rejections on a drifting host clock.

### 5.2 WebSocket Authentication

For private streams, send auth after connection:

```json
{"op": "auth", "args": ["<api_key>", <expires>, "<signature>"]}
```

Where `expires` = timestamp + 1000ms, `signature` = HMAC-SHA256(`"GET/realtime" + expires`, secretKey).

---

## 6. Operating Modes

| Parameter | Production | Demo |
|----------|-----------|------|
| REST URL | `api.bybit.com` | `api-demo.bybit.com` |
| WS Public | `stream.bybit.com/v5/public/{category}` | Same (real data) |
| WS Private | `stream.bybit.com/v5/private` | `stream-demo.bybit.com/v5/private` |
| API Keys | `BYBIT_PROD_API_KEY` / `BYBIT_PROD_API_SECRET` | `BYBIT_DEMO_API_KEY` / `BYBIT_DEMO_API_SECRET` |
| Balance | Real funds | Virtual (replenishable) |

**Phase 1-3:** Demo only. **Phase 4:** Production after 30+ days paper trading.

Switching is a single config: `MARKETDUMP_BYBIT_MODE = DEMO | PRODUCTION`, which selects BOTH the endpoint AND the credential pair (`BYBIT_DEMO_*` vs `BYBIT_PROD_*`) — there is no legacy fallback, and a missing pair for the active mode fails fast at startup. Demo uses real public market data with virtual funds.

---

## 7. Market Data — REST Endpoints (Public, Free)

### 7.1 `GET /v5/market/kline` — OHLCV Candles

| Param | Required | Description |
|-------|----------|-------------|
| `category` | Yes | `spot`, `linear`, `inverse` |
| `symbol` | Yes | e.g. `BTCUSDT` |
| `interval` | Yes | `1`, `5`, `15`, `60`, `240`, `D`, `W` |
| `limit` | No | Max 1000, default 200 |

Used intervals: `1` (precision entry), `5` (short-term), `60` (primary), `240` (medium-term), `D` (long-term).

### 7.2 `GET /v5/market/tickers` — 24h Stats

Returns all pairs without `symbol` param. Key fields: `lastPrice`, `price24hPcnt`, `volume24h`, `fundingRate`, `openInterest`, `bid1Price`/`ask1Price`.

### 7.3 `GET /v5/market/orderbook` — Order Book

Depth levels: 1, 25, 50, 100, 200 (linear max 500). Returns `b` (bids) and `a` (asks) arrays.

### 7.4 `GET /v5/market/instruments-info` — Trading Pair Specs

Critical for order validation: `minOrderQty`, `maxOrderQty`, `qtyStep`, `tickSize`, `minLeverage`, `maxLeverage`. Cached at startup, refreshed daily.

---

## 8. Market Data — WebSocket Streams

### 8.1 Connection Management

- **Heartbeat:** Send `{"op": "ping"}` every 20 seconds
- **Reconnection:** Exponential backoff (1s, 2s, 4s, 8s, 16s, max 30s), max 100 attempts, then graceful degradation
- **Subscriptions:** Up to ~100 topics per connection

### 8.2 Public Streams

| Stream | Purpose | Push Frequency |
|--------|---------|---------------|
| `publicTrade.{symbol}` | Tick-by-tick trades | Real-time |
| `orderbook.50.{symbol}` | Live order book (50 levels) | 20ms |
| `kline.{interval}.{symbol}` | Live candles (`confirm: true` = closed) | Per candle update |
| `tickers.{symbol}` | Price, volume, funding, OI | ~100ms |
| `liquidation.{symbol}` | Liquidation events | Max 1/sec/symbol |

### 8.3 Private Streams

| Stream | Purpose |
|--------|---------|
| `order` | Order status updates (New, Filled, Cancelled) |
| `execution` | Fill details (price, qty, fee, maker/taker) |
| `position` | Position changes (PnL, leverage, liq price) |
| `wallet` | Balance updates (equity, available, UPnL) |

### 8.4 Connection Architecture

```
[BybitCollector]
    |--- [Public WS: Linear] (~25 topics)
    |       |-- orderbook.50.BTCUSDT/ETHUSDT
    |       |-- publicTrade.BTCUSDT/ETHUSDT
    |       |-- kline.60/240.BTCUSDT/ETHUSDT
    |       |-- tickers.{all tracked symbols}
    |       |-- liquidation.BTCUSDT/ETHUSDT
    |
    |--- [Private WS] (4 topics)
            |-- order, execution, position, wallet
```

Total: 2 connections, ~29 topics. Far from limits (1000 public, 500 private).

---

## 9. Trading — REST Endpoints (Private)

### 9.1 `POST /v5/order/create` — Place Order

Key params: `category`, `symbol`, `side` (Buy/Sell), `orderType` (Market/Limit), `qty`, `price`, `timeInForce`, `takeProfit`, `stopLoss`, `tpslMode`, `reduceOnly`, `orderLinkId`.

**Time-in-force options:** GTC (default for limits), IOC (immediate partial), FOK (all or nothing), PostOnly (maker only).

### 9.2 `POST /v5/order/amend` — Modify Order

Modify price, qty, TP/SL without cancel+recreate.

### 9.3 `POST /v5/order/cancel` / `cancel-all`

Cancel individual or all orders. `cancel-all` is the emergency stop.

### 9.4 Position Management

- `GET /v5/position/list` — Current positions (critical for reconciliation)
- `POST /v5/position/set-leverage` — Our limit: max 3x
- `POST /v5/position/trading-stop` — Set/update TP/SL/trailing stop

### 9.5 Account

- `GET /v5/account/wallet-balance` — Portfolio value, available balance, margin rates
- `GET /v5/account/fee-rate` — Current fees for P&L calculation

---

## 10. Trading Pairs

### 10.1 Primary (always track + trade)

| Symbol | Category | Rationale |
|--------|----------|-----------|
| `BTCUSDT` | linear | Maximum liquidity |
| `ETHUSDT` | linear | DeFi ecosystem |

### 10.2 Secondary (track, trade on strong signal)

`SOLUSDT`, `BNBUSDT`, `XRPUSDT`, `ADAUSDT`, `AVAXUSDT`, `LINKUSDT` — all linear.

### 10.3 Why Linear Futures

| Factor | Spot | Linear Futures |
|--------|------|----------------|
| Short positions | No | Yes |
| Leverage | No | Yes (we limit 1-3x) |
| Maker fee | 0.10% | 0.02% (5x cheaper) |
| Taker fee | 0.10% | 0.055% (2x cheaper) |
| Liquidity | High | Very high |

---

## 11. Order Execution Strategy

### 11.1 Entry

| Situation | Type | TIF |
|----------|------|-----|
| Non-urgent, good price | Limit | GTC |
| Urgent signal | Market | — |
| Large order | Limit | PostOnly |

### 11.2 Exit Strategy

**Current (shipped):** Market entry with `tpslMode: "Full"` — a single TP + SL on the entire position, set atomically with order creation. The Bybit module stays a pure execution adapter; the SL/TP *values* are computed upstream.

**Exit geometry — volatility-adaptive ATR (C.P0, shipped `b55ced6`, enabled in DEMO at Loop 12).** SL/TP are derived from candle ATR by `AtrExitPlanner` (`strategy` module) instead of the legacy fixed +3% TP / 20% SL: `SL% = clamp(ATR% × exitAtrStopMultiplier, exitMinStopPercent, exitMaxStopPercent)`, `TP% = SL% × exitRewardRiskRatio`. Flag-gated by `MARKETDUMP_EXIT_ATR_ENABLED`; if ATR is unavailable at decision time the trade is `NoAction` (never a fabricated exit). Enabling is gated by a mandatory lookahead-free backtest pre-check. **The tuning policy for these parameters — and why they are currently frozen — is the durable contract in [ADR-006](006-adaptive-exit-tuning.md).**

**Phase 2 (future — `PositionManager`, strategy module):** multi-level / trailing exits:

```
Position opened at 100%:
  ├── 50% → TP1 (R:R ratio relative to SL distance)
  │     └── After fill: PositionManager calls setTradingStop() on remainder
  └── 50% → Trailing Stop (1.5× ATR, adapts to volatility)
```

The `PositionManager` would store an exit plan per position, watch fill events on the EventBus, and amend TP/SL/trailing via `setTradingStop()` with `tpslMode: "Partial"`, `tpSize`, and `trailingStop` (already supported by `BybitRestClient`). **Not yet built** — single full TP+SL is the shipped behavior.

### 11.3 Stop-Loss Policy

- **Always set on order creation** (same request)
- `slTriggerBy: MarkPrice` (resistant to wicks)
- **Stop distance is ATR-derived** (§11.2 / [ADR-006](006-adaptive-exit-tuning.md)); the fixed-percentage stop is the legacy fallback when `exitAtrEnabled=false`.
- **Risk-based sizing (C.P0):** position size is derived from the stop distance so risk-per-trade lands at target — `qty ≈ (portfolio × riskFraction) / stopDistance` — keeping max risk per trade ≤ 1% portfolio (well under the 5% notional cap). Wider ATR stops → smaller size; tighter stops → larger size.
- TP/SL prices are rounded **away from entry** to the instrument tick (`e3837cb`) so rounding never crosses the trigger side; price/qty use `BigDecimal` `tickSize`/`qtyStep` rounding (`124da8a`).

### 11.4 Position Reconciliation & Outcome Capture

**Position reconciliation** (`PositionReconciler`, startup + periodic):
1. `GET /v5/position/list` → exchange positions
2. `GET /v5/order/realtime` → open orders
3. Compare with internal state
4. Mismatch → alert + sync
5. Position without SL → set emergency SL

**Outcome capture** (`OutcomeReconciliationWorker`, every ~2 min; writes `DecisionOutcome` facts consumed by self-teaching, ADR-001 §11.5). Capturing a *realized* outcome per decision proved subtle under Bybit one-way-position semantics and required a hardening chain (Loops 9–16):

- **C.P0′ honest position-resolution** (`84702d9`): resolve a decision's outcome from realized closes, never from a fabricated mark.
- **C.P0″ capture fix** (`4fb5099`, review `fdec141`): drop the closed-PnL `side` gate that was suppressing ATR-exit captures; add a strict close-time lower bound and thread the decision side.
- **C.P0‴ never-orphan-a-live-position** (`2752dd0`): a decision is **never** terminal-orphaned while a live position of its symbol+side exists. Closed-PnL-first runs before the orphan path, so reaching it means no close; a live position ⇒ keep open. Handles a decision that *added* to a pre-existing aggregated one-way position whose `createdTime` predates the attribution grace.
- **C.P1 attribution hardening** (`00169e6`): **Bybit `position.createdTime` is sticky** under one-way aggregation (it does not advance when size is added), so it is not trusted for attribution; matches are bounded by realized opens instead, with honest telemetry.

Invariants: closed-PnL-first; never fabricate an outcome; null / zero-equity reads **defer** (don't terminal-close); a throw ⇒ defer. **Known limitation:** one-way position *aggregation* (multiple same-symbol-side decisions → one Bybit position) still strains the one-decision↔one-outcome model; the guard prevents wrong terminal-closes, but full size-aware attribution is deferred.

### 11.5 orderLinkId Convention

```
md-{YYYYMMDD}{HH}-{symbol}-{action}-{seq}
```

---

## 12. Rate Limits

### 12.1 REST

| Category | Limit |
|----------|-------|
| Market data | 120 req/s per IP |
| Place/amend/cancel | 10 req/s per UID per symbol |
| Query orders/positions | 10-50 req/s per UID |

Our usage (~1,263 req/day) is negligible vs limits.

### 12.2 WebSocket

| Type | Limit | Our Usage |
|------|-------|-----------|
| Public connections | 1,000/IP | 1 |
| Private connections | 500/5min | 1 |
| Topics/connection | ~100 | ~29 |

---

## 13. Error Handling

### 13.1 Key Error Codes

| Code | Meaning | Action |
|------|---------|--------|
| `0` | Success | Process |
| `10002` | Request timestamp / `recv_window` (clock skew) | Re-sign with server-time-synced timestamp, retry |
| `10006` | Rate limited | Wait for reset, retry |
| `110007` | Insufficient balance | Alert, reduce size |
| `110025` | Trading banned | CRITICAL: halt all |
| `170213` | Qty < minimum | Fix with instrumentsInfo |

### 13.2 Retry Strategy

| Error | Action |
|-------|--------|
| Rate limit | Wait `X-Bapi-Limit-Reset-Timestamp`, retry |
| Network timeout | 3x backoff |
| 5xx server | 3x backoff |
| Balance insufficient | Don't retry, alert |
| Parameter/sign error | Don't retry, fix |

---

## 14. Security

### 14.1 API Key Permissions

| Permission | Phase 1-3 (Demo) | Phase 4 (Live) |
|-----------|------------------|----------------|
| Read-Only (market) | Yes | Yes |
| Trade (derivatives) | Yes (demo) | Yes |
| Wallet (withdraw) | **NO** | **NO** |
| Transfer | **NO** | **NO** |

**Never give withdrawal permission.** If key leaks, max damage = bad trades, no fund loss.

### 14.2 IP Whitelist

Bind API key to server IP. Leaked key won't work from other IPs.

---

## 15. Execution Quality Metrics (Self-Teaching Integration)

Every trade logs:

| Metric | Purpose |
|--------|---------|
| Order-to-fill latency | Execution speed |
| Slippage (expected vs actual price) | Market impact |
| Fill rate (full vs partial) | Liquidity assessment |
| Maker vs taker ratio | Fee optimization |
| Reconnection frequency | Connection reliability |

These feed into the self-teaching loop (ADR-001 §11) to improve execution strategy over time.

---

## 16. Consequences

**Positive:**
- Real-time data via WebSocket enables timely signal detection
- REST execution is reliable and debuggable
- Demo mode provides risk-free testing with real market data
- Execution metrics feed self-teaching loop
- Single-exchange simplicity

**Negative / Risks:**
- Single exchange dependency — Bybit outage halts execution
- WebSocket disconnections require robust reconnection
- Demo fills may differ from production (liquidity)
- Exchange API changes require adapter updates

**Fallbacks:**
- WS disconnect → REST polling for market data
- Bybit outage → halt new trades, maintain positions via cached SL/TP
- Execution failure → retry with backoff, alert if persistent

**Testing:**
- Integration tests against demo API
- WebSocket reconnection/failover tests
- Order validation with edge-case instrument specs
- Paper trading validates full execution flow

---

## 17. Implementation Status

| Component | Status |
|-----------|--------|
| `build.gradle.kts` | ✅ Implemented |
| `BybitAuthSigner` | ✅ Implemented |
| `BybitEndpoints` | ✅ Implemented |
| `BybitRestClient` | ✅ Implemented |
| `BybitWsClient` | ✅ Implemented |
| `BybitResponses` | ✅ Implemented |
| `InstrumentRegistry` | ✅ Implemented |
| `PublicEventMapper` | ✅ Implemented |
| `SubscriptionPlan` | ✅ Implemented |
| `OrderLinkIdFactory` | ✅ Implemented |
| `PrivateAccountState` | ✅ Implemented |
| `PositionReconciler` | ✅ Implemented |
| `BybitCollectorImpl` | ✅ Implemented |
| `BybitTradeExecutorImpl` (REST-only, full TP+SL, ATR-derived SL/TP, tick/qty rounding) | ✅ Implemented (`b55ced6`/`e3837cb`/`124da8a`) |
| Strict v5 response DTOs (fail-fast contract) | ✅ Implemented (`88ddae5`) |
| Server-time-synced REST signing (no `10002` skew) | ✅ Implemented (`6d4aeed`/`cd97ee5`) |
| Credential selection by `bybitMode` (no fallback, fail-fast) | ✅ Implemented (`646044b`/`dbdd4f3`) |
| Market-data ingestion (per-topic subscribe, surfaced acks) | ✅ Implemented (`126b084`) |
| `OutcomeReconciliationWorker` + C.P0′→C.P1 capture hardening | ✅ Implemented (`84702d9`→`00169e6`) |
| `BybitModule` (Koin DI) | ✅ Implemented |
| Multi-level / trailing exit (`PositionManager`) | 🔲 Phase 2 (strategy module) |

---

## 18. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Spot trading needed or linear futures only? | Lean: futures only for MVP |
| 2 | Batch orders for multi-leg strategies? | Open |
| 3 | Optimal trailing stop distance? | Deferred to `PositionManager` (Phase 2); ATR-exit tuning governed by [ADR-006](006-adaptive-exit-tuning.md) |
| 4 | Support `inverse` contracts? | Lean: no, linear only |
| 5 | WebSocket order placement (lower latency)? | Open — REST simpler for now |

<!-- nudev: v1.0.21 | skill: adr | model: claude-opus-4-6 | revised 2026-06-04 by claude-opus-4-8: ATR exits + C.P0′→C.P1 reconciliation + ADR-006 -->
