package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitLinearTicker
import com.marketdump.bybit.client.BybitTickerDelta

/**
 * Merges Bybit v5 `tickers.{symbol}` snapshot/delta frames into a complete per-symbol ticker.
 *
 * The linear ticker stream is snapshot-then-delta: a `type:"snapshot"` frame carries the full
 * [BybitLinearTicker], then `type:"delta"` frames carry ONLY the fields that changed — per the v5
 * docs, "If a response param is not found in the message, then its value has not changed." Delta
 * frames are decoded into the all-nullable [BybitTickerDelta]; a `null` field means "unchanged".
 *
 * This cache keeps the last full snapshot per symbol and overlays each delta's non-null fields so
 * callers always map a complete, current ticker.
 *
 * Confined to BybitCollectorImpl's single message-processing coroutine; not independently thread-safe.
 */
internal class TickerSnapshotCache {

    private val lastBySymbol = mutableMapOf<String, BybitLinearTicker>()

    /** Store and return a snapshot for [symbol] (symbol taken from the topic, not the payload). */
    fun putSnapshot(symbol: String, snapshot: BybitLinearTicker): BybitLinearTicker {
        val stored = snapshot.copy(symbol = symbol)
        lastBySymbol[symbol] = stored
        return stored
    }

    /**
     * Overlay a delta's non-null fields onto the cached snapshot for [symbol].
     * @return the merged ticker, or `null` if no snapshot has been seen yet for this symbol.
     */
    fun applyDelta(symbol: String, delta: BybitTickerDelta): BybitLinearTicker? {
        val base = lastBySymbol[symbol] ?: return null
        val merged = base.copy(
            symbol = symbol,
            lastPrice = delta.lastPrice ?: base.lastPrice,
            price24hPcnt = delta.price24hPcnt ?: base.price24hPcnt,
            volume24h = delta.volume24h ?: base.volume24h,
            fundingRate = delta.fundingRate ?: base.fundingRate,
            openInterest = delta.openInterest ?: base.openInterest,
            openInterestValue = delta.openInterestValue ?: base.openInterestValue,
        )
        lastBySymbol[symbol] = merged
        return merged
    }
}
