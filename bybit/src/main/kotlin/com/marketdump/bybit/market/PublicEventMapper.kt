package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitLinearTicker
import com.marketdump.bybit.client.WsAllLiquidationData
import com.marketdump.bybit.client.WsKlineData
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlin.time.Instant

/**
 * Maps Bybit WebSocket payloads to core [MarketEvent] types.
 *
 * Conversions:
 * - Ticker → [MarketEvent.PriceUpdate] + [MarketEvent.DerivativeMetric]
 * - Kline → [MarketEvent.CandleUpdate]
 * - Liquidation → [MarketEvent.LiquidationEvent]
 *
 * All Bybit string-typed numbers are parsed with zero fallback.
 */
internal object PublicEventMapper {

    fun tickerToPriceUpdate(ticker: BybitLinearTicker, ts: Long): MarketEvent.PriceUpdate =
        MarketEvent.PriceUpdate(
            id = "bybit_ticker_${ticker.symbol}_$ts",
            timestamp = Instant.fromEpochMilliseconds(ts),
            source = DataSource.BYBIT,
            symbol = ticker.symbol,
            price = ticker.lastPrice.toDoubleOrZero(),
            volume24h = ticker.volume24h.toDoubleOrZero(),
            changePercent24h = ticker.price24hPcnt.toDoubleOrZero() * 100,
        )

    fun tickerToDerivativeMetric(ticker: BybitLinearTicker, ts: Long): MarketEvent.DerivativeMetric =
        MarketEvent.DerivativeMetric(
            id = "bybit_deriv_${ticker.symbol}_$ts",
            timestamp = Instant.fromEpochMilliseconds(ts),
            source = DataSource.BYBIT,
            symbol = ticker.symbol,
            fundingRate = ticker.fundingRate.toDoubleOrZero(),
            openInterest = ticker.openInterest.toDoubleOrZero(),
            openInterestValue = ticker.openInterestValue.toDoubleOrZero(),
        )

    fun klineToCandleUpdate(kline: WsKlineData, symbol: String, ts: Long): MarketEvent.CandleUpdate =
        MarketEvent.CandleUpdate(
            id = "bybit_kline_${symbol}_${kline.interval}_${kline.start}",
            timestamp = Instant.fromEpochMilliseconds(ts),
            source = DataSource.BYBIT,
            symbol = symbol,
            interval = kline.interval,
            open = kline.open.toDoubleOrZero(),
            high = kline.high.toDoubleOrZero(),
            low = kline.low.toDoubleOrZero(),
            close = kline.close.toDoubleOrZero(),
            volume = kline.volume.toDoubleOrZero(),
            confirmed = kline.confirm,
        )

    fun liquidationToEvent(liq: WsAllLiquidationData, ts: Long): MarketEvent.LiquidationEvent =
        MarketEvent.LiquidationEvent(
            id = "bybit_liq_${liq.symbol}_${liq.liqTime}_${liq.price}",
            timestamp = Instant.fromEpochMilliseconds(if (liq.liqTime > 0) liq.liqTime else ts),
            source = DataSource.BYBIT,
            symbol = liq.symbol,
            side = liq.side,
            size = liq.size.toDoubleOrZero(),
            price = liq.price.toDoubleOrZero(),
        )

    private fun String.toDoubleOrZero(): Double = toDoubleOrNull() ?: 0.0
}
