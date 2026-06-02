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
     * [interval] is the exchange-native code: minute codes ("1","5","60","240"…)
     * and fixed-duration "D"/"W". Calendar-month "M" has no fixed duration, so
     * its close time cannot be computed — implementations may treat it as
     * unsupported and FAIL CLOSED (every monthly row returned unconfirmed).
     * [category] selects the product (default "linear" perpetuals).
     *
     * [startTimeMs]/[endTimeMs] (epoch ms, inclusive) bound the window for
     * historical pagination — e.g. the exit backtest walking weeks of candles
     * in [limit]-sized pages. Both default to null (open-ended toward "now").
     * [endTimeMs] only bounds WHICH candles are returned; it does NOT define
     * confirmation. A returned candle is [MarketEvent.CandleUpdate.confirmed]
     * iff it has fully closed (start + interval) as of the data source's clock,
     * so the currently-forming candle is always unconfirmed — regardless of
     * whether a bound was supplied. (Implementations must not equate "a bound
     * was given" with "all rows are confirmed".)
     *
     * Throws on transport or contract failure — callers degrade per-symbol
     * rather than aborting the whole analysis cycle.
     */
    suspend fun getKlines(
        symbol: String,
        interval: String,
        limit: Int,
        category: String = "linear",
        startTimeMs: Long? = null,
        endTimeMs: Long? = null,
    ): List<MarketEvent.CandleUpdate>
}
