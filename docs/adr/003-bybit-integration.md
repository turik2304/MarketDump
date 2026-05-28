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

**Phase 1 (current):** Market entry with `tpslMode: "Full"` — single TP + SL on entire position, set atomically with order creation. Bybit module is a pure execution adapter.

**Phase 2 (strategy module):** Multi-level exit managed by a `PositionManager` in the `strategy` module:

```
Position opened at 100%:
  ├── 50% → TP1 (R:R ratio relative to SL distance)
  │     └── After fill: PositionManager calls setTradingStop() on remainder
  └── 50% → Trailing Stop (1.5× ATR, adapts to volatility)
```

The `PositionManager` stores an exit plan per position, watches fill events on the EventBus, and amends TP/SL/trailing via `setTradingStop()` with `tpslMode: "Partial"`, `tpSize`, and `trailingStop` parameters (already supported by `BybitRestClient`).

Exit values are determined by three layers: AI models suggest direction/timing, `RiskManager` constrains SL (1% portfolio risk) and sizing (5% cap), and strategy rules compute specific exit levels (R:R ratio for TP, ATR for trailing). Self-teaching (ADR-001 §11) calibrates these parameters from `DecisionOutcome` data over time.

### 11.3 Stop-Loss Policy

- **Always set on order creation** (same request)
- `slTriggerBy: MarkPrice` (resistant to wicks)
- Max risk per trade = 1% portfolio
- Formula: `SL = entry ± (portfolio × 0.01 / qty)`

### 11.4 Position Reconciliation

On startup + every 5 minutes:
1. `GET /v5/position/list` → exchange positions
2. `GET /v5/order/realtime` → open orders
3. Compare with internal state
4. Mismatch → alert + sync
5. Position without SL → set emergency SL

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
| `BybitTradeExecutorImpl` (REST-only, full TP+SL) | ✅ Implemented |
| `BybitModule` (Koin DI) | ✅ Implemented |
| Multi-level exit (`PositionManager`) | 🔲 Phase 2 (strategy module) |

---

## 18. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Spot trading needed or linear futures only? | Lean: futures only for MVP |
| 2 | Batch orders for multi-leg strategies? | Open |
| 3 | Optimal trailing stop distance? | Open — calibrate via backtesting |
| 4 | Support `inverse` contracts? | Lean: no, linear only |
| 5 | WebSocket order placement (lower latency)? | Open — REST simpler for now |

<!-- nudev: v1.0.21 | skill: adr | model: claude-opus-4-6 -->
