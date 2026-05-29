package com.marketdump.bybit.client

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class BybitResponse<T>(
    val retCode: Int,
    val retMsg: String,
    val result: T,
    val time: Long,
)

@Serializable
internal data class BybitAckResponse(
    val retCode: Int,
    val retMsg: String,
    val time: Long = 0,
)

@Serializable
internal data class BybitKlineResult(
    val symbol: String,
    val category: String,
    val list: List<List<String>>,
)

@Serializable
internal data class BybitTickerResult(
    val category: String,
    val list: List<BybitLinearTicker>,
)

@Serializable
internal data class BybitLinearTicker(
    val symbol: String,
    val lastPrice: String,
    val highPrice24h: String = "",
    val lowPrice24h: String = "",
    val prevPrice24h: String = "",
    val price24hPcnt: String = "",
    val volume24h: String = "",
    val turnover24h: String = "",
    val fundingRate: String = "",
    val nextFundingTime: String = "",
    val openInterest: String = "",
    val openInterestValue: String = "",
    val bid1Price: String = "",
    val ask1Price: String = "",
    val bid1Size: String = "",
    val ask1Size: String = "",
    val markPrice: String = "",
    val indexPrice: String = "",
)

@Serializable
internal data class BybitInstrumentResult(
    val category: String,
    val list: List<BybitInstrumentInfo>,
)

@Serializable
internal data class BybitInstrumentInfo(
    val symbol: String,
    val baseCoin: String = "",
    val quoteCoin: String = "",
    val status: String = "",
    val lotSizeFilter: LotSizeFilter = LotSizeFilter(),
    val priceFilter: PriceFilter = PriceFilter(),
    val leverageFilter: LeverageFilter = LeverageFilter(),
)

@Serializable
internal data class LotSizeFilter(
    val minOrderQty: String = "0",
    val maxOrderQty: String = "0",
    val qtyStep: String = "0",
)

@Serializable
internal data class PriceFilter(
    val minPrice: String = "0",
    val maxPrice: String = "0",
    val tickSize: String = "0",
)

@Serializable
internal data class LeverageFilter(
    val minLeverage: String = "1",
    val maxLeverage: String = "100",
    val leverageStep: String = "0.01",
)

@Serializable
internal data class BybitOrderResult(
    val orderId: String,
    val orderLinkId: String,
)

@Serializable
internal data class BybitPositionResult(
    val category: String,
    val list: List<BybitPositionItem>,
)

@Serializable
internal data class BybitPositionItem(
    val symbol: String,
    val side: String,
    val size: String,
    val entryPrice: String = "",
    val markPrice: String = "",
    val leverage: String = "",
    val unrealisedPnl: String = "",
    val cumRealisedPnl: String = "",
    val takeProfit: String = "",
    val stopLoss: String = "",
    val liqPrice: String = "",
    val positionIdx: String = "0",
    val createdTime: String = "",
    val updatedTime: String = "",
)

@Serializable
internal data class BybitWalletResult(
    val list: List<BybitWalletAccount>,
)

@Serializable
internal data class BybitWalletAccount(
    val accountType: String = "",
    val totalEquity: String = "",
    val totalWalletBalance: String = "",
    val totalAvailableBalance: String = "",
    val totalPerpUPL: String = "",
)

@Serializable
internal data class BybitOpenOrderResult(
    val category: String,
    val list: List<BybitOpenOrderItem>,
)

@Serializable
internal data class BybitOpenOrderItem(
    val orderId: String,
    val orderLinkId: String = "",
    val symbol: String,
    val side: String,
    val orderType: String = "",
    val price: String = "",
    val qty: String = "",
    val orderStatus: String = "",
    val takeProfit: String = "",
    val stopLoss: String = "",
    val createdTime: String = "",
)

// --- WebSocket message DTOs ---

@Serializable
internal data class WsFrame(
    val topic: String = "",
    val type: String = "",
    val ts: Long = 0,
    val op: String = "",
    val success: Boolean = true,
    val retMsg: String = "",
)

@Serializable
internal data class WsTickerMessage(
    val topic: String,
    val type: String,
    val ts: Long,
    val data: BybitLinearTicker,
)

@Serializable
internal data class WsKlineMessage(
    val topic: String,
    val type: String,
    val ts: Long,
    val data: List<WsKlineData>,
)

@Serializable
internal data class WsKlineData(
    val start: Long,
    val end: Long,
    val interval: String,
    val open: String,
    val close: String,
    val high: String,
    val low: String,
    val volume: String,
    val turnover: String = "",
    val confirm: Boolean,
    val timestamp: Long = 0,
)

@Serializable
internal data class WsTradeMessage(
    val topic: String,
    val type: String,
    val ts: Long,
    val data: List<WsTradeData>,
)

@Serializable
internal data class WsTradeData(
    @SerialName("T") val tradeTime: Long,
    @SerialName("s") val symbol: String,
    @SerialName("S") val side: String,
    @SerialName("v") val size: String,
    @SerialName("p") val price: String,
    @SerialName("i") val tradeId: String = "",
    @SerialName("BT") val isBlockTrade: Boolean = false,
)

@Serializable
internal data class WsLiquidationMessage(
    val topic: String,
    val type: String,
    val ts: Long,
    val data: List<WsAllLiquidationData>,
)

// Bybit v5 `allLiquidation.{symbol}` payload: `data` is an ARRAY of liquidations with
// short keys (the deprecated `liquidation.{symbol}` sent a single object instead).
@Serializable
internal data class WsAllLiquidationData(
    @SerialName("T") val liqTime: Long = 0,
    @SerialName("s") val symbol: String = "",
    @SerialName("S") val side: String = "",
    @SerialName("v") val size: String = "",
    @SerialName("p") val price: String = "",
)

// --- Private WS DTOs ---

@Serializable
internal data class WsOrderMessage(
    val topic: String = "order",
    val data: List<WsOrderData> = emptyList(),
)

@Serializable
internal data class WsOrderData(
    val orderId: String = "",
    val orderLinkId: String = "",
    val symbol: String = "",
    val side: String = "",
    val orderType: String = "",
    val price: String = "",
    val qty: String = "",
    val cumExecQty: String = "",
    val cumExecValue: String = "",
    val avgPrice: String = "",
    val orderStatus: String = "",
    val takeProfit: String = "",
    val stopLoss: String = "",
    val createdTime: String = "",
    val updatedTime: String = "",
)

@Serializable
internal data class WsExecutionMessage(
    val topic: String = "execution",
    val data: List<WsExecutionData> = emptyList(),
)

@Serializable
internal data class WsExecutionData(
    val orderId: String = "",
    val execId: String = "",
    val execPrice: String = "",
    val execQty: String = "",
    val execFee: String = "",
    val execType: String = "",
    val side: String = "",
    val isMaker: Boolean = false,
    val symbol: String = "",
    val orderLinkId: String = "",
)

@Serializable
internal data class WsPositionMessage(
    val topic: String = "position",
    val data: List<WsPositionData> = emptyList(),
)

@Serializable
internal data class WsPositionData(
    val symbol: String = "",
    val side: String = "",
    val size: String = "",
    val entryPrice: String = "",
    val leverage: String = "",
    val positionValue: String = "",
    val unrealisedPnl: String = "",
    val cumRealisedPnl: String = "",
    val takeProfit: String = "",
    val stopLoss: String = "",
    val liqPrice: String = "",
    val markPrice: String = "",
    val positionIdx: String = "0",
    val updatedTime: String = "",
)

@Serializable
internal data class WsWalletMessage(
    val topic: String = "wallet",
    val data: List<WsWalletData> = emptyList(),
)

@Serializable
internal data class WsWalletData(
    val accountType: String = "",
    val totalEquity: String = "",
    val totalWalletBalance: String = "",
    val totalAvailableBalance: String = "",
    val totalPerpUPL: String = "",
)

@Serializable
internal data class BybitClosedPnlResult(
    val category: String = "",
    val list: List<BybitClosedPnlItem> = emptyList(),
    val nextPageCursor: String = "",
)

@Serializable
internal data class BybitClosedPnlItem(
    val symbol: String = "",
    val orderId: String = "",
    val side: String = "",
    val qty: String = "",
    val orderPrice: String = "",
    val orderType: String = "",
    val execType: String = "",
    val closedSize: String = "",
    val cumEntryValue: String = "",
    val avgEntryPrice: String = "",
    val cumExitValue: String = "",
    val avgExitPrice: String = "",
    val closedPnl: String = "",
    val fillCount: String = "",
    val leverage: String = "",
    val createdTime: String = "",
    val updatedTime: String = "",
    val orderLinkId: String = "",
)
