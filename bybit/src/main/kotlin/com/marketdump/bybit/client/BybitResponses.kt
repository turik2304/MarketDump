package com.marketdump.bybit.client

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Bybit v5 contract DTOs (REST + WebSocket), modeled STRICTLY against the v5 docs.
 *
 * Contract rules (fail-fast — we want to detect schema drift, not paper over it):
 *   1. Every property carries an explicit @SerialName("<exact json key>").
 *   2. A field the contract emits on every message of its kind is NON-NULLABLE with NO default —
 *      if it is absent or has the wrong JSON type, deserialization THROWS and the frame is rejected.
 *   3. A field the docs mark conditional (category/product/account specific, e.g. option-only,
 *      futures-only, pre-market, stop-order-only) is NULLABLE `Type? = null` — in kotlinx a nullable
 *      property still requires the key present UNLESS it has a default, so `= null` is the only way to
 *      tolerate a documented-absent field. We do NOT use defaults for any other purpose.
 *   4. JSON types are exact: a QUOTED number ("12.3") is a String; an UNQUOTED number (12) is
 *      Int/Long; a JSON boolean is Boolean. (positionIdx/triggerDirection = Int; ts/start/end/
 *      timestamp/creationTime/seq = Long; confirm/isMaker/reduceOnly/closeOnTrigger/BT/RPI = Boolean;
 *      nextFundingTime/createdTime/updatedTime are QUOTED epoch-ms STRINGS.)
 *
 * The decoding Json uses `ignoreUnknownKeys = true` (Bybit adds fields additively; we model only the
 * fields we consume plus the documented always-present ones and let the long tail be dropped) and
 * does NOT set `coerceInputValues`, so a null/type-mismatch on a modeled field fails loudly.
 *
 * Two deliberate exceptions, documented at their definitions: [WsFrame] (a lenient routing probe, not
 * a data contract) and the ticker snapshot/delta split ([BybitLinearTicker] vs [BybitTickerDelta]).
 */

// --- REST envelope (every v5 REST response; result present on the success path) ---

@Serializable
internal data class BybitResponse<T>(
    @SerialName("retCode") val retCode: Int,
    @SerialName("retMsg") val retMsg: String,
    @SerialName("result") val result: T,
    @SerialName("time") val time: Long,
)

@Serializable
internal data class BybitAckResponse(
    @SerialName("retCode") val retCode: Int,
    @SerialName("retMsg") val retMsg: String,
    @SerialName("time") val time: Long,
)

// --- REST: /v5/market/tickers, /v5/market/kline (linear). result is a full snapshot. ---

@Serializable
internal data class BybitTickerResult(
    @SerialName("category") val category: String,
    // REST tickers always returns full objects, so the strict snapshot [BybitLinearTicker] fits.
    @SerialName("list") val list: List<BybitLinearTicker>,
)

@Serializable
internal data class BybitKlineResult(
    @SerialName("symbol") val symbol: String,
    @SerialName("category") val category: String,
    // Each inner array: [start, open, high, low, close, volume, turnover] (strings, reverse-chrono).
    @SerialName("list") val list: List<List<String>>,
)

// --- REST: /v5/market/instruments-info (linear) ---

@Serializable
internal data class BybitInstrumentResult(
    @SerialName("category") val category: String,
    @SerialName("nextPageCursor") val nextPageCursor: String,
    @SerialName("list") val list: List<BybitInstrumentInfo>,
)

@Serializable
internal data class BybitInstrumentInfo(
    @SerialName("symbol") val symbol: String,
    @SerialName("baseCoin") val baseCoin: String,
    @SerialName("quoteCoin") val quoteCoin: String,
    @SerialName("status") val status: String,
    @SerialName("lotSizeFilter") val lotSizeFilter: LotSizeFilter,
    @SerialName("priceFilter") val priceFilter: PriceFilter,
    @SerialName("leverageFilter") val leverageFilter: LeverageFilter,
)

@Serializable
internal data class LotSizeFilter(
    @SerialName("minOrderQty") val minOrderQty: String,
    @SerialName("maxOrderQty") val maxOrderQty: String,
    @SerialName("qtyStep") val qtyStep: String,
)

@Serializable
internal data class PriceFilter(
    @SerialName("minPrice") val minPrice: String,
    @SerialName("maxPrice") val maxPrice: String,
    @SerialName("tickSize") val tickSize: String,
)

@Serializable
internal data class LeverageFilter(
    @SerialName("minLeverage") val minLeverage: String,
    @SerialName("maxLeverage") val maxLeverage: String,
    @SerialName("leverageStep") val leverageStep: String,
)

// --- REST: /v5/order/create (ACK only — orderId/orderLinkId present on the success path) ---

@Serializable
internal data class BybitOrderResult(
    @SerialName("orderId") val orderId: String,
    @SerialName("orderLinkId") val orderLinkId: String,
)

// --- REST: /v5/position/list (linear). Entry price key is `avgPrice` (NOT entryPrice). ---

@Serializable
internal data class BybitPositionResult(
    @SerialName("category") val category: String,
    @SerialName("nextPageCursor") val nextPageCursor: String,
    @SerialName("list") val list: List<BybitPositionItem>,
)

@Serializable
internal data class BybitPositionItem(
    @SerialName("symbol") val symbol: String,
    // "" (present) when flat in one-way mode.
    @SerialName("side") val side: String,
    @SerialName("size") val size: String,
    // v5 REST returns the entry price under key `avgPrice`; we keep the Kotlin name `entryPrice`.
    @SerialName("avgPrice") val entryPrice: String,
    @SerialName("markPrice") val markPrice: String,
    @SerialName("leverage") val leverage: String,
    @SerialName("unrealisedPnl") val unrealisedPnl: String,
    @SerialName("cumRealisedPnl") val cumRealisedPnl: String,
    @SerialName("takeProfit") val takeProfit: String,
    @SerialName("stopLoss") val stopLoss: String,
    @SerialName("liqPrice") val liqPrice: String,
    // Unquoted JSON integer (0 one-way, 1 hedge-buy, 2 hedge-sell).
    @SerialName("positionIdx") val positionIdx: Int,
    @SerialName("createdTime") val createdTime: String,
    @SerialName("updatedTime") val updatedTime: String,
)

// --- REST: /v5/account/wallet-balance (UNIFIED). Top-level totals only; nested coin[] dropped. ---

@Serializable
internal data class BybitWalletResult(
    @SerialName("list") val list: List<BybitWalletAccount>,
)

@Serializable
internal data class BybitWalletAccount(
    @SerialName("accountType") val accountType: String,
    @SerialName("totalEquity") val totalEquity: String,
    @SerialName("totalAvailableBalance") val totalAvailableBalance: String,
    // Exact v5 casing: 'totalPerpUPL' (uppercase UPL).
    @SerialName("totalPerpUPL") val totalPerpUPL: String,
)

// --- REST: /v5/order/realtime (open orders, linear). Empty-string sentinels, never absent. ---

@Serializable
internal data class BybitOpenOrderResult(
    @SerialName("category") val category: String,
    @SerialName("nextPageCursor") val nextPageCursor: String,
    @SerialName("list") val list: List<BybitOpenOrderItem>,
)

@Serializable
internal data class BybitOpenOrderItem(
    @SerialName("orderId") val orderId: String,
    @SerialName("orderLinkId") val orderLinkId: String,
    @SerialName("symbol") val symbol: String,
    @SerialName("side") val side: String,
    @SerialName("orderType") val orderType: String,
    @SerialName("price") val price: String,
    @SerialName("qty") val qty: String,
    @SerialName("orderStatus") val orderStatus: String,
    @SerialName("takeProfit") val takeProfit: String,
    @SerialName("stopLoss") val stopLoss: String,
    @SerialName("createdTime") val createdTime: String,
    @SerialName("updatedTime") val updatedTime: String,
)

// --- REST: /v5/position/closed-pnl (linear). Note: response has NO orderLinkId field. ---

@Serializable
internal data class BybitClosedPnlResult(
    @SerialName("category") val category: String,
    @SerialName("nextPageCursor") val nextPageCursor: String,
    @SerialName("list") val list: List<BybitClosedPnlItem>,
)

@Serializable
internal data class BybitClosedPnlItem(
    @SerialName("symbol") val symbol: String,
    @SerialName("orderId") val orderId: String,
    @SerialName("side") val side: String,
    @SerialName("qty") val qty: String,
    @SerialName("orderPrice") val orderPrice: String,
    @SerialName("orderType") val orderType: String,
    @SerialName("execType") val execType: String,
    @SerialName("closedSize") val closedSize: String,
    @SerialName("cumEntryValue") val cumEntryValue: String,
    @SerialName("avgEntryPrice") val avgEntryPrice: String,
    @SerialName("cumExitValue") val cumExitValue: String,
    @SerialName("avgExitPrice") val avgExitPrice: String,
    @SerialName("closedPnl") val closedPnl: String,
    @SerialName("fillCount") val fillCount: String,
    @SerialName("leverage") val leverage: String,
    @SerialName("createdTime") val createdTime: String,
    @SerialName("updatedTime") val updatedTime: String,
)

// --- WebSocket routing probe (NOT a data contract) ---

/**
 * Lenient discriminator decoded from EVERY raw WS frame to extract whatever routing fields are
 * present — data frames carry topic/type/ts, subscribe acks carry op/success/retMsg. Because these
 * frame shapes are mutually exclusive, this is the ONE DTO that intentionally keeps defaults so a
 * frame missing a field it doesn't have never throws. It is a probe, not a modeled contract.
 */
@Serializable
internal data class WsFrame(
    @SerialName("topic") val topic: String = "",
    @SerialName("type") val type: String = "",
    @SerialName("ts") val ts: Long = 0,
    @SerialName("op") val op: String = "",
    @SerialName("success") val success: Boolean = true,
    @SerialName("retMsg") val retMsg: String = "",
)

// --- WS public: tickers.{symbol} (linear) — snapshot/delta split ---

/**
 * The linear `tickers.{symbol}` stream is snapshot-then-delta: a `type:"snapshot"` frame carries the
 * full object, then `type:"delta"` frames carry ONLY the changed fields ("If a response param is not
 * found in the message, then its value has not changed"). We therefore model the two frame kinds with
 * two types:
 *   - [BybitLinearTicker] (this type) is the strict SNAPSHOT contract — the fields the app consumes
 *     are non-null, so a snapshot missing one throws (fail-fast). Deltas must NOT be decoded into it.
 *   - [BybitTickerDelta] is the all-nullable wire type for delta frames.
 * Non-consumed snapshot fields (high/low/prev/bid/ask/mark/index/turnover/nextFundingTime/...) are
 * intentionally not modeled and dropped via ignoreUnknownKeys.
 */
@Serializable
internal data class BybitLinearTicker(
    @SerialName("symbol") val symbol: String,
    @SerialName("lastPrice") val lastPrice: String,
    @SerialName("price24hPcnt") val price24hPcnt: String,
    @SerialName("volume24h") val volume24h: String,
    @SerialName("fundingRate") val fundingRate: String,
    @SerialName("openInterest") val openInterest: String,
    @SerialName("openInterestValue") val openInterestValue: String,
)

/** Delta wire type: every consumed ticker field is nullable (absent == unchanged). Merged onto the
 *  last [BybitLinearTicker] snapshot by [com.marketdump.bybit.market.TickerSnapshotCache]. */
@Serializable
internal data class BybitTickerDelta(
    @SerialName("symbol") val symbol: String? = null,
    @SerialName("lastPrice") val lastPrice: String? = null,
    @SerialName("price24hPcnt") val price24hPcnt: String? = null,
    @SerialName("volume24h") val volume24h: String? = null,
    @SerialName("fundingRate") val fundingRate: String? = null,
    @SerialName("openInterest") val openInterest: String? = null,
    @SerialName("openInterestValue") val openInterestValue: String? = null,
)

@Serializable
internal data class WsTickerMessage(
    @SerialName("topic") val topic: String,
    @SerialName("type") val type: String,
    @SerialName("ts") val ts: Long,
    @SerialName("data") val data: BybitLinearTicker,
)

@Serializable
internal data class WsTickerDeltaMessage(
    @SerialName("topic") val topic: String,
    @SerialName("type") val type: String,
    @SerialName("ts") val ts: Long,
    @SerialName("data") val data: BybitTickerDelta,
)

// --- WS public: kline.{interval}.{symbol} (snapshot-only; every field present each push) ---

@Serializable
internal data class WsKlineMessage(
    @SerialName("topic") val topic: String,
    @SerialName("type") val type: String,
    @SerialName("ts") val ts: Long,
    @SerialName("data") val data: List<WsKlineData>,
)

@Serializable
internal data class WsKlineData(
    @SerialName("start") val start: Long,
    @SerialName("end") val end: Long,
    @SerialName("interval") val interval: String,
    @SerialName("open") val open: String,
    @SerialName("close") val close: String,
    @SerialName("high") val high: String,
    @SerialName("low") val low: String,
    @SerialName("volume") val volume: String,
    @SerialName("turnover") val turnover: String,
    @SerialName("confirm") val confirm: Boolean,
    @SerialName("timestamp") val timestamp: Long,
)

// --- WS public: allLiquidation.{symbol} (snapshot-only; data is an ARRAY of short-key objects) ---

@Serializable
internal data class WsLiquidationMessage(
    @SerialName("topic") val topic: String,
    @SerialName("type") val type: String,
    @SerialName("ts") val ts: Long,
    @SerialName("data") val data: List<WsAllLiquidationData>,
)

// `S` is the side of the LIQUIDATED POSITION (Buy => a long was liquidated); `p` is the bankruptcy
// price; `T` is the liquidation time (ms). The deprecated `liquidation.{symbol}` sent a single object.
@Serializable
internal data class WsAllLiquidationData(
    @SerialName("T") val liqTime: Long,
    @SerialName("s") val symbol: String,
    @SerialName("S") val side: String,
    @SerialName("v") val size: String,
    @SerialName("p") val price: String,
)

// --- WS public: publicTrade.{symbol} (snapshot-only). DEAD CODE: never subscribed/handled; kept
//     v5-aligned for future use. `id` is option-only; `L` (tick direction) is perp/futures-only. ---

@Serializable
internal data class WsTradeMessage(
    @SerialName("topic") val topic: String,
    @SerialName("type") val type: String,
    @SerialName("ts") val ts: Long,
    @SerialName("id") val id: String? = null,
    @SerialName("data") val data: List<WsTradeData>,
)

@Serializable
internal data class WsTradeData(
    @SerialName("T") val tradeTime: Long,
    @SerialName("s") val symbol: String,
    @SerialName("S") val side: String,
    @SerialName("v") val size: String,
    @SerialName("p") val price: String,
    @SerialName("L") val tickDirection: String? = null,
    @SerialName("i") val tradeId: String,
    @SerialName("BT") val isBlockTrade: Boolean,
    @SerialName("RPI") val isRpiTrade: Boolean,
    @SerialName("seq") val seq: Long,
)

// --- WS private: order. DEAD CODE: subscribed but no handler in BybitCollectorImpl; kept aligned. ---

@Serializable
internal data class WsOrderMessage(
    @SerialName("topic") val topic: String,
    @SerialName("creationTime") val creationTime: Long,
    @SerialName("data") val data: List<WsOrderData>,
)

@Serializable
internal data class WsOrderData(
    @SerialName("orderId") val orderId: String,
    @SerialName("orderLinkId") val orderLinkId: String,
    @SerialName("category") val category: String,
    @SerialName("symbol") val symbol: String,
    @SerialName("side") val side: String,
    @SerialName("orderType") val orderType: String,
    @SerialName("price") val price: String,
    @SerialName("qty") val qty: String,
    @SerialName("cumExecQty") val cumExecQty: String,
    @SerialName("cumExecValue") val cumExecValue: String,
    @SerialName("cumExecFee") val cumExecFee: String,
    @SerialName("avgPrice") val avgPrice: String,
    @SerialName("leavesQty") val leavesQty: String,
    @SerialName("orderStatus") val orderStatus: String,
    @SerialName("timeInForce") val timeInForce: String,
    @SerialName("triggerPrice") val triggerPrice: String,
    @SerialName("takeProfit") val takeProfit: String,
    @SerialName("stopLoss") val stopLoss: String,
    // Unquoted JSON boolean / integer.
    @SerialName("reduceOnly") val reduceOnly: Boolean,
    @SerialName("closeOnTrigger") val closeOnTrigger: Boolean,
    @SerialName("positionIdx") val positionIdx: Int,
    @SerialName("createdTime") val createdTime: String,
    @SerialName("updatedTime") val updatedTime: String,
    // Conditional per v5 docs (absent for some categories / non-stop orders).
    @SerialName("createType") val createType: String? = null,
    @SerialName("stopOrderType") val stopOrderType: String? = null,
    @SerialName("triggerDirection") val triggerDirection: Int? = null,
)

// --- WS private: execution (push-event; each data[] element is a complete fill record) ---

@Serializable
internal data class WsExecutionMessage(
    @SerialName("topic") val topic: String,
    @SerialName("data") val data: List<WsExecutionData>,
)

@Serializable
internal data class WsExecutionData(
    @SerialName("category") val category: String,
    @SerialName("symbol") val symbol: String,
    @SerialName("orderId") val orderId: String,
    @SerialName("orderLinkId") val orderLinkId: String,
    @SerialName("side") val side: String,
    @SerialName("execId") val execId: String,
    @SerialName("execPrice") val execPrice: String,
    @SerialName("execQty") val execQty: String,
    @SerialName("execFee") val execFee: String,
    // Wide enum (Trade/Funding/AdlTrade/BustTrade/...) — kept as raw String, never a typed enum.
    @SerialName("execType") val execType: String,
    @SerialName("isMaker") val isMaker: Boolean,
)

// --- WS private: position (push-event; full position object per change). Key is `entryPrice`. ---

@Serializable
internal data class WsPositionMessage(
    @SerialName("topic") val topic: String,
    @SerialName("data") val data: List<WsPositionData>,
)

@Serializable
internal data class WsPositionData(
    @SerialName("symbol") val symbol: String,
    // "" (present) when flat in one-way mode.
    @SerialName("side") val side: String,
    @SerialName("size") val size: String,
    // The WS `position` stream uses key `entryPrice` (REST /v5/position/list uses `avgPrice`).
    @SerialName("entryPrice") val entryPrice: String,
    @SerialName("leverage") val leverage: String,
    @SerialName("positionValue") val positionValue: String,
    @SerialName("unrealisedPnl") val unrealisedPnl: String,
    @SerialName("cumRealisedPnl") val cumRealisedPnl: String,
    @SerialName("takeProfit") val takeProfit: String,
    @SerialName("stopLoss") val stopLoss: String,
    @SerialName("liqPrice") val liqPrice: String,
    @SerialName("markPrice") val markPrice: String,
    // Unquoted JSON integer.
    @SerialName("positionIdx") val positionIdx: Int,
    @SerialName("updatedTime") val updatedTime: String,
)

// --- WS private: wallet (push-event; full account snapshot). Top-level totals only. ---

@Serializable
internal data class WsWalletMessage(
    @SerialName("topic") val topic: String,
    @SerialName("creationTime") val creationTime: Long,
    @SerialName("data") val data: List<WsWalletData>,
)

@Serializable
internal data class WsWalletData(
    @SerialName("accountType") val accountType: String,
    @SerialName("totalEquity") val totalEquity: String,
    @SerialName("totalAvailableBalance") val totalAvailableBalance: String,
    // Exact v5 casing: 'totalPerpUPL' (uppercase UPL). Nested coin[] array intentionally omitted.
    @SerialName("totalPerpUPL") val totalPerpUPL: String,
)
