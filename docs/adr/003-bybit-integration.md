# ADR-003: Bybit API v5 Integration

**Status:** Proposed  
**Date:** 2026-02-22  
**Authors:** Artur Sibagatullin  
**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md)

---

## 1. Context

Bybit is our exchange for obtaining real-time market data and executing trades. Unlike Santiment (analytics), Bybit is the "eyes and hands" of the system: we see current prices, order book, trades, and trade through it.

Bybit API v5 is a unified API for all products (spot, linear futures, inverse futures, options).

**References:**
- REST API: `https://api.bybit.com`
- Demo REST: `https://api-demo.bybit.com`
- WebSocket Public (spot): `wss://stream.bybit.com/v5/public/spot`
- WebSocket Public (linear): `wss://stream.bybit.com/v5/public/linear`
- WebSocket Private: `wss://stream.bybit.com/v5/private`
- WebSocket Demo Private: `wss://stream-demo.bybit.com/v5/private`
- Documentation: https://bybit-exchange.github.io/docs/v5/intro
- API Explorer: https://bybit-exchange.github.io/docs/api-explorer/v5/market/market

---

## 2. Authentication

### 2.1 REST API

Public endpoints (market data) do not require authorization. Private endpoints (trading, account) require an HMAC-SHA256 signature.

**Headers for private requests:**

| Header | Description |
|--------|----------|
| `X-BAPI-API-KEY` | API key |
| `X-BAPI-TIMESTAMP` | Current timestamp in milliseconds |
| `X-BAPI-SIGN` | HMAC-SHA256 signature |
| `X-BAPI-RECV-WINDOW` | Request validity window (ms), default 5000 |

**Signature generation:**

```
signaturePayload = timestamp + apiKey + recvWindow + queryString (for GET) or body (for POST)
signature = HMAC-SHA256(signaturePayload, secretKey).toHex()
```

**Example in Kotlin (pseudocode):**

```kotlin
fun sign(
    timestamp: Long,
    apiKey: String,
    secretKey: String,
    recvWindow: Long = 5000,
    payload: String  // query string or JSON body
): String {
    val message = "$timestamp$apiKey$recvWindow$payload"
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secretKey.toByteArray(), "HmacSHA256"))
    return mac.doFinal(message.toByteArray()).toHex()
}
```

### 2.2 WebSocket Authentication

For private WebSocket streams, an auth message is sent after connection:

```json
{
    "op": "auth",
    "args": [
        "<api_key>",
        <expires>,
        "<signature>"
    ]
}
```

Where `expires` = current timestamp + 1000 (ms), and `signature` = HMAC-SHA256(`"GET/realtime" + expires`, secretKey).

---

## 3. Operating Modes

### 3.1 Two Modes: Production and Demo

| Parameter | Production (Live) | Demo (Paper Trading) |
|----------|-------------------|---------------------|
| REST URL | `https://api.bybit.com` | `https://api-demo.bybit.com` |
| WS Public | `wss://stream.bybit.com/v5/public/{category}` | Use production (same data) |
| WS Private | `wss://stream.bybit.com/v5/private` | `wss://stream-demo.bybit.com/v5/private` |
| API Keys | Separate (mainnet) | Separate (demo) |
| Balance | Real funds | Virtual funds (replenishable) |

**Strategy:**
- **Phase 1-3 (MVP → Learning):** Demo only. All trades via `api-demo.bybit.com`
- **Phase 4 (Live):** Switch to production after 30+ days of successful paper trading

Switching is a **single configuration variable**: `BYBIT_MODE=demo|live`.

**Important:** Demo mode uses **real public market data** (same public WebSocket feeds as production) together with a **virtual account balance** for execution. This gives realistic market conditions without risking real funds.

### 3.2 Account Mode

We use **Unified Trading Account (UTA)** — single account for spot + derivatives.

| Parameter | Value |
|----------|---------|
| `accountType` | `UNIFIED` |
| Margin | Shared across instruments |
| Leverage | Configured per-symbol |

---

## 4. Market Data — REST Endpoints

All market data endpoints are **public** (no authorization) and **free**.

### 4.1 GET `/v5/market/kline` — Candlestick (OHLCV) Data

**Purpose:** Historical and current candles for analysis. Foundation of price action.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair, e.g. `BTCUSDT` |
| `interval` | string | Yes | `1`, `3`, `5`, `15`, `30`, `60`, `120`, `240`, `360`, `720`, `D`, `W`, `M` |
| `start` | integer | No | Start timestamp (ms) |
| `end` | integer | No | End timestamp (ms) |
| `limit` | integer | No | Number of records, max 1000, default 200 |

**Response format:**

```json
{
    "retCode": 0,
    "result": {
        "symbol": "BTCUSDT",
        "category": "linear",
        "list": [
            [
                "1670608800000",   // startTime (ms)
                "17071",           // open
                "17073",           // high
                "17027",           // low
                "17055.5",         // close
                "268611",          // volume
                "15829405.783"     // turnover (value in quote currency)
            ]
        ]
    }
}
```

**Used intervals:**

| Interval | Code | Purpose in MarketDump |
|----------|-----|------------------------|
| 1 minute | `1` | Precision entry/exit timing |
| 5 minutes | `5` | Short-term pattern detection |
| 1 hour | `60` | Primary analysis timeframe |
| 4 hours | `240` | Medium-term trend analysis |
| 1 day | `D` | Daily overview, long-term trend |

### 4.2 GET `/v5/market/tickers` — 24h Ticker Stats

**Purpose:** Quick overview of current market state: price, volume, 24h change.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse`, `option` |
| `symbol` | string | No | Specific pair (if not specified — all pairs) |

**Key response fields (linear):**

| Field | Description |
|------|----------|
| `lastPrice` | Last price |
| `highPrice24h` / `lowPrice24h` | Max/min for 24h |
| `prevPrice24h` | Price 24h ago |
| `price24hPcnt` | 24h change (%) |
| `volume24h` | Volume for 24h (in base currency) |
| `turnover24h` | Turnover for 24h (in quote currency) |
| `fundingRate` | Current funding rate |
| `nextFundingTime` | Next funding settlement time |
| `openInterest` | Open Interest |
| `bid1Price` / `ask1Price` | Best bid/ask |
| `bid1Size` / `ask1Size` | Best bid/ask size |

**Usage:** One request without `symbol` returns ALL pairs — ideal for screener and market overview.

### 4.3 GET `/v5/market/orderbook` — Order Book

**Purpose:** Order book depth. See large bid/ask walls, identify support/resistance, assess liquidity.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse`, `option` |
| `symbol` | string | Yes | Trading pair |
| `limit` | integer | No | Depth: 1, 25, 50, 100, 200 (spot max 200, linear max 500) |

**Response:** Arrays `b` (bids) and `a` (asks), each element = `[price, size]`.

### 4.4 GET `/v5/market/recent-trade` — Recent Trades

**Purpose:** Recent trades on the exchange. Useful for order flow analysis.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse`, `option` |
| `symbol` | string | Yes | Trading pair |
| `limit` | integer | No | max 1000, default 500 |

### 4.5 GET `/v5/market/instruments-info` — Trading Pair Info

**Purpose:** Critical for trading — minimum order size, price step, quantity step, max leverage.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse`, `option` |
| `symbol` | string | No | Specific pair |
| `status` | string | No | `Trading`, `Settling`, `Closed` |

**Key response fields (linear):**

| Field | Description | Why we need it |
|------|----------|----------|
| `symbol` | Trading pair | Identification |
| `baseCoin` / `quoteCoin` | Base/quote currency | Calculations |
| `status` | `Trading` / `Settling` / `Closed` | Filtering |
| `lotSizeFilter.minOrderQty` | Minimum order size | Validation before order |
| `lotSizeFilter.maxOrderQty` | Maximum order size | Validation |
| `lotSizeFilter.qtyStep` | Quantity step | Round qty |
| `priceFilter.minPrice` | Minimum price | Validation |
| `priceFilter.maxPrice` | Maximum price | Validation |
| `priceFilter.tickSize` | Price step | Round price |
| `leverageFilter.minLeverage` | Minimum leverage | Risk management |
| `leverageFilter.maxLeverage` | Maximum leverage | Hard limit |
| `leverageFilter.leverageStep` | Leverage step | Round leverage |

**IMPORTANT:** This data is cached at startup and updated once per day. Without it, orders cannot be formed correctly.

---

## 5. Market Data — WebSocket Streams

WebSocket is the primary method for obtaining real-time data. Push model, no polling.

### 5.1 Connection URLs

| Type | URL |
|-----|-----|
| Public Spot | `wss://stream.bybit.com/v5/public/spot` |
| Public Linear | `wss://stream.bybit.com/v5/public/linear` |
| Public Inverse | `wss://stream.bybit.com/v5/public/inverse` |
| Private | `wss://stream.bybit.com/v5/private` |
| Private Demo | `wss://stream-demo.bybit.com/v5/private` |

### 5.2 Topic Subscription

```json
{
    "op": "subscribe",
    "args": [
        "orderbook.50.BTCUSDT",
        "publicTrade.BTCUSDT",
        "tickers.BTCUSDT",
        "kline.60.BTCUSDT"
    ]
}
```

One connection can subscribe to **multiple topics**. Max ~100 subscriptions per connection.

### 5.3 Heartbeat (Ping/Pong)

Bybit requires periodic ping to maintain the connection:

```json
{"op": "ping"}
```

Response: `{"op": "pong", ...}`

Recommended to send **every 20 seconds**. If missed, the connection will close.

### 5.4 Public Stream: `publicTrade.{symbol}`

**Purpose:** Tick-by-tick stream of all trades. Latest data on price movement.

**Push frequency:** Real-time (every trade)

**Message format:**

```json
{
    "topic": "publicTrade.BTCUSDT",
    "type": "snapshot",
    "ts": 1672304486868,
    "data": [
        {
            "T": 1672304486865,     // trade timestamp (ms)
            "s": "BTCUSDT",        // symbol
            "S": "Buy",            // side: "Buy" or "Sell"
            "v": "0.001",          // size (qty)
            "p": "16578.50",       // price
            "L": "PlusTick",       // tick direction
            "i": "20f43950-d8dd-5b31-9112-a178eb6023af",  // trade ID
            "BT": false            // is block trade
        }
    ]
}
```

**Usage:** Filter large trades (> $50K), track aggressor side (Buy/Sell dominance).

### 5.5 Public Stream: `orderbook.{depth}.{symbol}`

**Purpose:** Live order book. See where large orders are placed, support/resistance levels.

**Depths:** `1` (best bid/ask only), `50`, `200`, `500` (linear only)

**Push frequency:**
- depth 1: 10ms
- depth 50: 20ms
- depth 200: 100ms
- depth 500: 100ms

**Message types:**
- `snapshot` — full order book (sent first after subscription)
- `delta` — incremental updates

**Message format (snapshot):**

```json
{
    "topic": "orderbook.50.BTCUSDT",
    "type": "snapshot",
    "ts": 1672304484978,
    "data": {
        "s": "BTCUSDT",
        "b": [                        // bids [price, size]
            ["16578.50", "0.534"],
            ["16578.00", "1.202"]
        ],
        "a": [                        // asks [price, size]
            ["16578.75", "0.122"],
            ["16579.00", "0.828"]
        ],
        "u": 18521288,                // update ID
        "seq": 7961638724
    }
}
```

**Delta processing:**
- If price from delta already exists in local book → update size
- If size = 0 → delete this level
- If price is new → insert in correct position

**Our choice:** `orderbook.50.BTCUSDT` — 50 levels, balance between depth and load.

### 5.6 Public Stream: `kline.{interval}.{symbol}`

**Purpose:** Live candles without need to poll REST API.

**Message format:**

```json
{
    "topic": "kline.60.BTCUSDT",
    "type": "snapshot",
    "ts": 1672304484978,
    "data": [
        {
            "start": 1672304400000,    // candle start time (ms)
            "end": 1672308000000,      // candle end time (ms)
            "interval": "60",
            "open": "16649.50",
            "close": "16677.00",
            "high": "16677.00",
            "low": "16649.50",
            "volume": "234.456",
            "turnover": "3907335.56",
            "confirm": false,          // false = candle still forming
            "timestamp": 1672304486978
        }
    ]
}
```

**Key field:** `confirm` — when `true`, candle is closed and final. React only on `confirm: true` for signals.

### 5.7 Public Stream: `tickers.{symbol}`

**Purpose:** Aggregated data: last price, 24h stats, funding rate, open interest — all in one stream.

**Push frequency:** ~100ms

**Key fields in message:**

| Field | Description |
|------|----------|
| `lastPrice` | Last price |
| `highPrice24h` / `lowPrice24h` | 24h range |
| `price24hPcnt` | % change |
| `volume24h` / `turnover24h` | Volume |
| `fundingRate` | Current funding rate |
| `nextFundingTime` | Funding settlement time |
| `openInterest` / `openInterestValue` | Open Interest |
| `bid1Price` / `ask1Price` | Best bid/ask |
| `markPrice` | Mark price (for liquidations) |
| `indexPrice` | Index price |

**Note:** For funding rate and open interest, we can use this stream instead of Santiment — same data but real-time and free. Santiment provides more granularity (historical analytics), but for instant values — Bybit ticker is better.

### 5.8 Public Stream: `liquidation.{symbol}`

**Purpose:** Liquidations are powerful signals. Cascade of liquidations causes sharp moves.

**Push frequency:** max 1/second per symbol

**Message format:**

```json
{
    "topic": "liquidation.BTCUSDT",
    "type": "snapshot",
    "ts": 1672304484978,
    "data": {
        "price": "16580.00",
        "side": "Sell",            // long positions liquidated
        "size": "2.345",
        "symbol": "BTCUSDT",
        "updatedTime": 1672304484978
    }
}
```

**Signals:**
- Series of large Sell liquidations → **longs being liquidated, cascade down**
- Series of large Buy liquidations → **shorts being liquidated, cascade up (short squeeze)**
- Spike of both-side liquidations → **high volatility, stay out**

---

## 6. Private Streams (Account)

### 6.1 `order` — Order Updates

**Purpose:** Real-time status of our orders. Know instantly when order is filled, cancelled, or modified.

**Subscribe:** `{"op": "subscribe", "args": ["order"]}`

**Key fields:**

| Field | Description |
|------|----------|
| `orderId` | Unique order ID |
| `symbol` | Trading pair |
| `side` | Buy/Sell |
| `orderType` | Limit/Market |
| `price` | Order price |
| `qty` | Quantity |
| `cumExecQty` | Executed quantity |
| `cumExecValue` | Executed value |
| `avgPrice` | Average execution price |
| `orderStatus` | `New`, `PartiallyFilled`, `Filled`, `Cancelled`, `Rejected` |
| `takeProfit` / `stopLoss` | TP/SL values |
| `createdTime` / `updatedTime` | Timestamps |

### 6.2 `execution` — Fill Notifications

**Purpose:** Details of each fill. One order can execute in parts — each part comes as separate event.

**Key fields:**

| Field | Description |
|------|----------|
| `orderId` | Order ID |
| `execId` | Unique execution ID |
| `execPrice` | Execution price |
| `execQty` | Executed quantity |
| `execFee` | Commission |
| `execType` | `Trade`, `Funding`, `AdlTrade`, `BustTrade` |
| `side` | Buy/Sell |
| `isMaker` | Boolean — were we maker (lower commission) |

### 6.3 `position` — Position Updates

**Purpose:** State of our open positions. PnL, leverage, liquidation price.

**Key fields:**

| Field | Description |
|------|----------|
| `symbol` | Trading pair |
| `side` | Buy (long) / Sell (short) |
| `size` | Position size |
| `entryPrice` | Average entry price |
| `leverage` | Current leverage |
| `positionValue` | Position value |
| `unrealisedPnl` | Unrealized P&L |
| `cumRealisedPnl` | Realized P&L |
| `takeProfit` / `stopLoss` | TP/SL |
| `liqPrice` | Liquidation price |
| `markPrice` | Mark price |

### 6.4 `wallet` — Balance Updates

**Purpose:** Account balance in real-time. Monitor equity, margin, P&L.

**Key fields:**

| Field | Description |
|------|----------|
| `accountType` | `UNIFIED` |
| `totalEquity` | Total account value |
| `totalWalletBalance` | Wallet balance |
| `totalAvailableBalance` | Available for trading |
| `totalPerpUPL` | Unrealized P&L on perpetual |
| `coin[].coin` | Currency (e.g. USDT) |
| `coin[].equity` | Equity in this currency |
| `coin[].walletBalance` | Balance |
| `coin[].availableToWithdraw` | Available for withdrawal |
| `coin[].unrealisedPnl` | Unrealized P&L |

---

## 7. Trading — REST Endpoints

### 7.1 POST `/v5/order/create` — Place Order

**Main endpoint for opening/closing positions.**

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair |
| `side` | string | Yes | `Buy`, `Sell` |
| `orderType` | string | Yes | `Market`, `Limit` |
| `qty` | string | Yes | Quantity (in base currency) |
| `price` | string | For Limit | Price |
| `timeInForce` | string | No | `GTC`, `IOC`, `FOK`, `PostOnly` |
| `takeProfit` | string | No | TP price |
| `stopLoss` | string | No | SL price |
| `tpslMode` | string | No | `Full`, `Partial` |
| `reduceOnly` | bool | No | Only for closing position |
| `closeOnTrigger` | bool | No | Close on trigger activation |
| `orderLinkId` | string | No | Our custom ID (for tracking) |

**Time In Force (TIF) options:**

| TIF | Description | When used |
|-----|----------|-----------------|
| `GTC` | Good Till Cancel — stays until filled or cancelled | Limit entry orders |
| `IOC` | Immediate or Cancel — fill what possible, cancel rest | Quick partial fill |
| `FOK` | Fill or Kill — all or nothing | When full size or nothing |
| `PostOnly` | Maker only — cancel if becomes taker | Commission savings |

**Example: open long position (linear futures):**

```json
POST /v5/order/create
{
    "category": "linear",
    "symbol": "BTCUSDT",
    "side": "Buy",
    "orderType": "Limit",
    "qty": "0.01",
    "price": "95000",
    "timeInForce": "GTC",
    "takeProfit": "100000",
    "stopLoss": "93000",
    "tpslMode": "Full",
    "orderLinkId": "md-2026022201-btc-long"
}
```

**Example: close position (market sell):**

```json
POST /v5/order/create
{
    "category": "linear",
    "symbol": "BTCUSDT",
    "side": "Sell",
    "orderType": "Market",
    "qty": "0.01",
    "reduceOnly": true,
    "orderLinkId": "md-2026022202-btc-close"
}
```

### 7.2 POST `/v5/order/amend` — Modify Order

**Purpose:** Modify price or quantity of open order without canceling and recreating.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair |
| `orderId` | string | * | Order ID (or orderLinkId) |
| `orderLinkId` | string | * | Our custom ID |
| `price` | string | No | New price |
| `qty` | string | No | New quantity |
| `takeProfit` | string | No | New TP |
| `stopLoss` | string | No | New SL |

### 7.3 POST `/v5/order/cancel` — Cancel Order

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `spot`, `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair |
| `orderId` | string | * | Order ID (or orderLinkId) |
| `orderLinkId` | string | * | Our custom ID |

### 7.4 POST `/v5/order/cancel-all` — Cancel All Orders

Cancels all open orders for specified symbol/category. **Used as emergency stop.**

### 7.5 GET `/v5/order/realtime` — Open Orders

Get list of current open orders. Used for reconciliation on system startup.

### 7.6 GET `/v5/order/history` — Order History

Get order history. For audit and execution analysis.

---

## 8. Position Management

### 8.1 GET `/v5/position/list` — Current Positions

**Purpose:** Get current open positions. Critical for reconciliation on restart.

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `linear`, `inverse` |
| `symbol` | string | No | Specific pair |
| `settleCoin` | string | No | e.g. `USDT` |

### 8.2 POST `/v5/position/set-leverage` — Set Leverage

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair |
| `buyLeverage` | string | Yes | Leverage for long |
| `sellLeverage` | string | Yes | Leverage for short |

**Our policy:**
- **Maximum leverage: 3x** (hard limit in code, not API limit)
- For most trades: **1x-2x**
- Leverage > 3x → forbidden (risk management override)

### 8.3 POST `/v5/position/trading-stop` — Set TP/SL/Trailing

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `category` | string | Yes | `linear`, `inverse` |
| `symbol` | string | Yes | Trading pair |
| `takeProfit` | string | No | TP price |
| `stopLoss` | string | No | SL price |
| `trailingStop` | string | No | Trailing stop distance |
| `tpslMode` | string | No | `Full` (entire position), `Partial` |
| `tpSize` / `slSize` | string | No | Size for partial TP/SL |
| `tpTriggerBy` / `slTriggerBy` | string | No | `MarkPrice`, `IndexPrice`, `LastPrice` |

**Our policy:**
- **Stop-Loss is mandatory** for each position (hard rule, ADR-001 Section 6)
- `slTriggerBy` = `MarkPrice` (more resistant to wicks)
- Trailing stop — apply when position is in profit > 2% (lock in profits)

### 8.4 POST `/v5/position/set-tpsl-mode` — TP/SL Mode

Choose between `Full` (TP/SL on entire position) and `Partial` (can partially lock in).

**Strategy:** Use `Partial` — lock 50% at first TP, keep 50% with trailing stop.

---

## 9. Account Endpoints

### 9.1 GET `/v5/account/wallet-balance` — Wallet Balance

| Parameter | Type | Required | Description |
|----------|-----|----------|----------|
| `accountType` | string | Yes | `UNIFIED` |
| `coin` | string | No | Specific coin (e.g. `USDT`) |

**Key response fields:**

| Field | Description | For |
|------|----------|---------|
| `totalEquity` | Total account value | Portfolio value |
| `totalWalletBalance` | Balance without unrealized PnL | Base balance |
| `totalAvailableBalance` | Available for new positions | Position sizing |
| `totalPerpUPL` | Unrealized PnL on perpetual | Monitoring |
| `totalInitialMargin` | Used margin | Risk monitoring |
| `totalMaintenanceMargin` | Maintenance margin | Liquidation risk |
| `accountIMRate` | Initial margin rate | Risk % |
| `accountMMRate` | Maintenance margin rate | Danger zone indicator |

### 9.2 GET `/v5/account/fee-rate` — Fee Rates

Get current fees for accurate P&L calculation.

**Standard Bybit fees (VIP 0):**

| Type | Maker | Taker |
|-----|-------|-------|
| Spot | 0.10% | 0.10% |
| Linear Futures | 0.02% | 0.055% |
| Inverse Futures | 0.02% | 0.055% |

**Conclusion:** Futures are significantly cheaper than spot. For active trading, linear futures are preferred.

---

## 10. Trading Pairs — What We Trade

### 10.1 Primary Pairs (always track + trade)

| Symbol | Category | Purpose |
|--------|----------|-------|
| `BTCUSDT` | linear | BTC — market foundation, maximum liquidity |
| `ETHUSDT` | linear | ETH — #2, DeFi ecosystem |

### 10.2 Secondary Pairs (track, trade on strong signal)

| Symbol | Category | Purpose |
|--------|----------|-------|
| `SOLUSDT` | linear | Volatile alt-L1, good liquidity |
| `BNBUSDT` | linear | Utility token, stable |
| `XRPUSDT` | linear | Institutional narrative |
| `ADAUSDT` | linear | Retail-driven volatility |
| `AVAXUSDT` | linear | DeFi infrastructure |
| `LINKUSDT` | linear | Oracle leader |

### 10.3 Why Linear Futures (USDT Perpetual)

| Factor | Spot | Linear Futures |
|--------|------|---------------|
| Long positions | Yes | Yes |
| Short positions | No | **Yes** |
| Leverage | No | **Yes (we limit to 1-3x)** |
| Maker commission | 0.10% | **0.02%** (5x cheaper) |
| Taker commission | 0.10% | **0.055%** (2x cheaper) |
| Liquidity | High | **Very high** (usually > spot) |
| Funding | No | Yes (cost of carry) |
| Liquidation | No | Yes (risk!) |

**Decision:** Main instrument — **USDT perpetual futures** with 1-3x leverage. Spot — for long-term accumulation (Phase 4+).

---

## 11. Rate Limits

### 11.1 REST API

| Endpoint Category | Rate Limit | Scope |
|-------------------|-----------|-------|
| Market data (kline, tickers, etc.) | 120 req/s | Per IP |
| Place order | 10 req/s | Per UID per symbol |
| Amend order | 10 req/s | Per UID per symbol |
| Cancel order | 10 req/s | Per UID per symbol |
| Cancel all | 10 req/s | Per UID |
| Get order/position/wallet | 10-50 req/s | Per UID |

**Response headers for tracking:**

| Header | Description |
|--------|----------|
| `X-Bapi-Limit` | Maximum limit |
| `X-Bapi-Limit-Status` | Remaining count |
| `X-Bapi-Limit-Reset-Timestamp` | When it resets |

### 11.2 WebSocket

| Type | Limit |
|-----|-------|
| Public connections per IP | 1,000 |
| Private connections per 5 min | 500 |
| Subscriptions per connection | ~100 topics |
| Subscribe requests | 10 req/s |

**Our pattern:** 2 public connections (spot + linear) + 1 private connection = 3 total. Far from limits.

---

## 12. WebSocket Connection Management

### 12.1 Reconnection Strategy

```
On connection break:
1. Wait 1 second
2. Reconnect
3. Re-subscribe to all topics
4. If failure — exponential backoff (1s, 2s, 4s, 8s, 16s, max 30s)
5. Max 100 attempts, then alert and graceful degradation
```

### 12.2 Connection Architecture

```
[BybitCollector]
    |
    |--- [Public WS Connection: Linear]
    |       |-- orderbook.50.BTCUSDT
    |       |-- orderbook.50.ETHUSDT
    |       |-- publicTrade.BTCUSDT
    |       |-- publicTrade.ETHUSDT
    |       |-- kline.60.BTCUSDT
    |       |-- kline.60.ETHUSDT
    |       |-- kline.240.BTCUSDT
    |       |-- kline.240.ETHUSDT
    |       |-- tickers.BTCUSDT
    |       |-- tickers.ETHUSDT
    |       |-- tickers.SOLUSDT
    |       |-- ... (secondary pairs - tickers only)
    |       |-- liquidation.BTCUSDT
    |       |-- liquidation.ETHUSDT
    |
    |--- [Private WS Connection]
            |-- order
            |-- execution
            |-- position
            |-- wallet
```

**Total subscriptions:** ~25-30 topics. Far from limit ~100.

### 12.3 Data Flow

```
[WebSocket Message]
    |
    v
[Message Parser] -- deserialize JSON to typed Kotlin objects
    |
    v
[Event Normalizer] -- convert to MarketEvent (shared model from ADR-001)
    |
    v
[SharedFlow / Channel] -- emit to subscribers
    |
    +---> [Storage Engine] -- persist to PostgreSQL
    +---> [Analysis Engine] -- feed to AI analysis
    +---> [Risk Manager] -- check position limits, liquidation proximity
```

---

## 13. Data Models (Kotlin)

### 13.1 REST Response Wrapper

```kotlin
@Serializable
data class BybitResponse<T>(
    val retCode: Int,        // 0 = success
    val retMsg: String,      // "OK" or error message
    val result: T,
    val time: Long           // server timestamp
)
```

### 13.2 Kline Data

```kotlin
// internal — Bybit-specific DTO
@Serializable
internal data class BybitKlineResult(
    val symbol: String,
    val category: String,
    val list: List<List<String>>  // [startTime, open, high, low, close, volume, turnover]
)

// internal — parsed representation
internal data class Candle(
    val symbol: String,
    val startTime: Instant,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val turnover: Double,
    val interval: String,
    val confirmed: Boolean = true
)
```

### 13.3 Ticker Data

```kotlin
@Serializable
data class BybitLinearTicker(
    val symbol: String,
    val lastPrice: String,
    val highPrice24h: String,
    val lowPrice24h: String,
    val prevPrice24h: String,
    val price24hPcnt: String,
    val volume24h: String,
    val turnover24h: String,
    val fundingRate: String,
    val nextFundingTime: String,
    val openInterest: String,
    val openInterestValue: String,
    val bid1Price: String,
    val ask1Price: String,
    val bid1Size: String,
    val ask1Size: String,
    val markPrice: String,
    val indexPrice: String
)
```

### 13.4 Order

```kotlin
@Serializable
data class CreateOrderRequest(
    val category: String,
    val symbol: String,
    val side: String,           // "Buy" | "Sell"
    val orderType: String,      // "Market" | "Limit"
    val qty: String,
    val price: String? = null,
    val timeInForce: String? = null,
    val takeProfit: String? = null,
    val stopLoss: String? = null,
    val tpslMode: String? = null,
    val reduceOnly: Boolean? = null,
    val orderLinkId: String? = null
)

@Serializable
data class OrderResult(
    val orderId: String,
    val orderLinkId: String
)
```

### 13.5 Instrument Info (for order validation)

```kotlin
data class InstrumentSpec(
    val symbol: String,
    val baseCoin: String,
    val quoteCoin: String,
    val status: String,
    val minOrderQty: Double,
    val maxOrderQty: Double,
    val qtyStep: Double,
    val minPrice: Double,
    val maxPrice: Double,
    val tickSize: Double,
    val minLeverage: Double,
    val maxLeverage: Double,
    val leverageStep: Double
) {
    // Round qty to valid step
    fun roundQty(qty: Double): Double =
        (qty / qtyStep).toLong() * qtyStep

    // Round price to valid tick
    fun roundPrice(price: Double): Double =
        (price / tickSize).toLong() * tickSize

    // Validate order parameters
    fun validateOrder(qty: Double, price: Double?): List<String> {
        val errors = mutableListOf<String>()
        if (qty < minOrderQty) errors += "qty $qty < minOrderQty $minOrderQty"
        if (qty > maxOrderQty) errors += "qty $qty > maxOrderQty $maxOrderQty"
        if (price != null) {
            if (price < minPrice) errors += "price $price < minPrice $minPrice"
            if (price > maxPrice) errors += "price $price > maxPrice $maxPrice"
        }
        return errors
    }
}
```

### 13.6 Mapping to Core Interfaces

`BybitCollectorImpl` converts internal models to `MarketEvent` from `core`:

```kotlin
// bybit/src/.../BybitCollectorImpl.kt
internal fun BybitLinearTicker.toMarketEvent(): MarketEvent.PriceUpdate {
    return MarketEvent.PriceUpdate(
        id = "bybit_ticker_${symbol}_${System.currentTimeMillis()}",
        timestamp = Clock.System.now(),
        source = DataSource.BYBIT,
        symbol = symbol,
        price = lastPrice.toDouble(),
        volume24h = volume24h.toDouble(),
        changePercent24h = price24hPcnt.toDouble() * 100
    )
}
```

`BybitExecutorImpl` implements `TradeExecutor` from `core`:

```kotlin
// core/src/.../api/TradeExecutor.kt — PUBLIC interface
interface TradeExecutor {
    suspend fun openPosition(decision: TradingDecision): ExecutionResult
    suspend fun closePosition(symbol: String, reason: String): ExecutionResult
    suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult
    suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult
    suspend fun getOpenPositions(): List<Position>
    suspend fun getBalance(): PortfolioBalance
}
```

**Principle:** `strategy` module calls `TradeExecutor.openPosition(decision)` without knowing Bybit REST API is underneath. Can be replaced with mock for tests.

---

## 14. Order Execution Strategy

### 14.1 Entry Orders

| Situation | Order Type | TIF | Reason |
|----------|-----------|-----|---------|
| Non-urgent, good price | Limit | GTC | Wait for price, save commission |
| Urgent signal, need entry now | Market | — | Guaranteed execution |
| Large order | Limit | PostOnly | Maker only, minimum commission |

### 14.2 Exit Strategy (Multi-level TP)

```
Position opened at 100% qty:
  ├── 50% — TP1 (near target, ~2-3% profit)
  │     └── After fill: set trailing stop on remaining 50%
  └── 50% — Trailing Stop (lock in profits, let winners run)
        └── Trail distance = 1.5x ATR (Average True Range)
```

This is implemented via `tpslMode: "Partial"` and `tpSize`/`slSize` parameters.

### 14.3 Stop-Loss Policy

- **Always set when opening position** (in same `create-order` request)
- `slTriggerBy: "MarkPrice"` — protection against manipulation wicks
- Max risk per trade = 1% portfolio (from ADR-001)
- Formula: `SL price = entry ± (portfolio × 0.01 / qty)`

### 14.4 orderLinkId Convention

Our format for tracking:

```
md-{YYYYMMDD}{HH}-{symbol}-{action}-{seq}
```

Examples:
- `md-2026022214-btc-open-001` — open BTC position
- `md-2026022214-btc-tp1-001` — first take profit
- `md-2026022214-btc-close-001` — close

---

## 15. Error Handling

### 15.1 Common Error Codes

| retCode | Description | Action |
|---------|----------|--------|
| `0` | Success | Process normally |
| `10001` | Parameter error | Log, fix request, don't retry |
| `10003` | API key invalid | Alert! Check config |
| `10004` | Sign error | Check signature logic |
| `10006` | Rate limit exceeded | Backoff, retry after reset |
| `10010` | IP not in whitelist | Alert! Check settings |
| `110001` | Order not exist | Stale order, skip |
| `110007` | Insufficient balance | Alert! Check portfolio |
| `110012` | Insufficient available balance | Reduce qty, retry |
| `110013` | No position to close | Position already closed |
| `110017` | Reduce-only rule violated | Order direction wrong |
| `110025` | Trading banned by Bybit | CRITICAL: stop all trading |
| `170213` | Order qty less than min | Use instrumentsInfo to fix |

### 15.2 Retry Strategy

| Error | Action |
|--------|--------|
| Rate limit (10006) | Wait `X-Bapi-Limit-Reset-Timestamp`, retry |
| Network timeout | Retry 3x with backoff |
| 5xx server error | Retry 3x with backoff |
| Balance insufficient (110007/110012) | Don't retry, alert, reduce size |
| Parameter error (10001) | Don't retry, fix logic |
| Sign error (10004) | Don't retry, fix auth |

### 15.3 Critical Safety: Order Reconciliation

On every system startup and every 5 minutes:

```
1. GET /v5/position/list → current positions on exchange
2. GET /v5/order/realtime → open orders on exchange
3. Compare with our internal state
4. If mismatch → ALERT + sync internal state with exchange
5. Check: each position has stop-loss → if not, set emergency SL
```

---

## 16. Security

### 16.1 API Key Permissions

When creating an API key on Bybit, set **minimum necessary permissions:**

| Permission | Phase 1-3 (Demo) | Phase 4 (Live) |
|-----------|-------------------|----------------|
| Read-Only (market data) | Yes | Yes |
| Trade (spot) | No | As needed |
| Trade (derivatives) | Yes (demo) | Yes |
| Wallet (withdraw) | **NO** | **NO** |
| Transfer | **NO** | **NO** |

**CRITICAL: Never give Withdraw permission to API key.** If key leaks — max damage = failed trades, but no fund withdrawal.

### 16.2 IP Whitelist

Bind API key to server IP address. Even if key leaks — won't work from other IP.

### 16.3 Key Storage

- **Current MVP approach:** store keys in `core/config/ApiKeys.kt` as documented in ADR-001 Section 11.3
- `ApiKeys.kt` must be in `.gitignore`
- **Before production:** migrate to environment variables or a secrets manager

---

## 17. Estimated API Usage

### 17.1 REST API (daily)

| Endpoint | Frequency | Per Day |
|----------|-----------|---------|
| `/v5/market/kline` (historical backfill) | On startup, then rarely | ~50 |
| `/v5/market/instruments-info` | 1x/day | 1 |
| `/v5/market/tickers` (all) | Every 5 min | 288 |
| `/v5/account/wallet-balance` | Every 5 min | 288 |
| `/v5/position/list` | Every 5 min | 288 |
| `/v5/order/realtime` | Every 5 min | 288 |
| `/v5/order/create` | ~5-20 orders/day | 20 |
| `/v5/order/amend` | ~5-10/day | 10 |
| `/v5/order/cancel` | ~5-10/day | 10 |
| `/v5/position/set-leverage` | ~2-5/day | 5 |
| `/v5/position/trading-stop` | ~5-15/day | 15 |
| **TOTAL** | | **~1,263** |

At 120 req/s limit — this is negligible load. **No issues with rate limits.**

### 17.2 WebSocket

| Stream | Connections | Topics |
|--------|------------|--------|
| Public linear | 1 | ~25 |
| Private | 1 | 4 |
| **TOTAL** | **2** | **~29** |

At 1,000 public + 500 private connections limit — headroom is enormous.

---

## 18. Open Questions

| # | Question | Status |
|---|--------|--------|
| 1 | Do we need spot trading or is linear futures enough? | Lean: futures only for MVP |
| 2 | Use batch orders for multi-leg strategies? | Open |
| 3 | Need `fast-execution` private stream (lower latency)? | Open: probably no for medium-term |
| 4 | What trail distance is optimal for trailing stop? | Open: calibrate via backtesting |
| 5 | Need support for `inverse` contracts? | Lean: no, linear only (USDT) |
| 6 | Use WebSocket Trade (place orders via WS)? | Open: REST simpler for now |
