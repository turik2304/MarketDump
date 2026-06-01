package com.marketdump.core.api

import com.marketdump.core.model.MarketEvent

/**
 * Read-only market-data port for on-demand OHLCV candles.
 *
 * Deliberately distinct from [DataCollector] (streaming ingestion) and
 * [TradeExecutor] (account/order API): this fetches a point-in-time candle
 * snapshot at analysis time so the AI sees higher-timeframe structure without
 * depending on sparse persisted candles (WS klines are easily displaced by the
 * tick firehose in the timestamp-ordered event store).
 *
 * Implemented by an exchange adapter and bound `named("bybit")` in its DI
 * module, mirroring the existing internal-impl → core-port pattern.
 */
interface KlineProvider {
    /**
     * Most recent [limit] candles for [symbol]/[interval], returned
     * OLDEST→NEWEST (callers and prompt rendering assume ascending time).
     *
     * [interval] is the exchange-native code (Bybit linear uses minute codes
     * "1","5","60","240" plus "D"/"W"/"M"). [category] selects the product
     * (default "linear" perpetuals).
     *
     * Throws on transport or contract failure — callers degrade per-symbol
     * rather than aborting the whole analysis cycle.
     */
    suspend fun getKlines(
        symbol: String,
        interval: String,
        limit: Int,
        category: String = "linear",
    ): List<MarketEvent.CandleUpdate>
}
