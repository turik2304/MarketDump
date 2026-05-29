package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitTickerDelta
import com.marketdump.bybit.client.BybitLinearTicker
import com.marketdump.bybit.client.WsTickerDeltaMessage
import com.marketdump.bybit.client.WsTickerMessage
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class TickerSnapshotCacheTest {

    // Same config as the production decoder: drop unknown keys, fail on missing/null modeled fields.
    private val json = Json { ignoreUnknownKeys = true }

    private fun snapshot(symbol: String, last: String, funding: String = "0.0001") = BybitLinearTicker(
        symbol = symbol,
        lastPrice = last,
        price24hPcnt = "0.01",
        volume24h = "100",
        fundingRate = funding,
        openInterest = "10",
        openInterestValue = "1000",
    )

    @Test
    fun `delta before any snapshot returns null`() {
        val cache = TickerSnapshotCache()
        assertNull(cache.applyDelta("BTCUSDT", BybitTickerDelta(lastPrice = "50000")))
    }

    @Test
    fun `delta overlays only non-null fields onto the last snapshot`() {
        val cache = TickerSnapshotCache()
        cache.putSnapshot("BTCUSDT", snapshot("BTCUSDT", last = "50000", funding = "0.0001"))

        // Delta carries only a new openInterest; everything else is unchanged (null).
        val merged = cache.applyDelta("BTCUSDT", BybitTickerDelta(openInterest = "20"))!!

        assertEquals("50000", merged.lastPrice)      // preserved from snapshot
        assertEquals("0.0001", merged.fundingRate)   // preserved
        assertEquals("20", merged.openInterest)      // overlaid from delta
        assertEquals("BTCUSDT", merged.symbol)
    }

    @Test
    fun `successive deltas accumulate onto the cached state`() {
        val cache = TickerSnapshotCache()
        cache.putSnapshot("ETHUSDT", snapshot("ETHUSDT", last = "3000"))
        cache.applyDelta("ETHUSDT", BybitTickerDelta(lastPrice = "3010"))
        val merged = cache.applyDelta("ETHUSDT", BybitTickerDelta(fundingRate = "0.0002"))!!

        assertEquals("3010", merged.lastPrice)       // from the first delta
        assertEquals("0.0002", merged.fundingRate)   // from the second delta
    }

    @Test
    fun `symbol is taken from the cache key, not the payload`() {
        val cache = TickerSnapshotCache()
        // A snapshot whose payload symbol disagrees with the topic key: key wins.
        val stored = cache.putSnapshot("BTCUSDT", snapshot("WRONG", last = "50000"))
        assertEquals("BTCUSDT", stored.symbol)
    }

    @Test
    fun `a delta frame missing lastPrice deserializes (nullable wire type)`() {
        // Real Bybit delta: only changed fields present. Must NOT throw.
        val raw = """{"topic":"tickers.BTCUSDT","type":"delta","ts":1,"data":{"fundingRate":"0.0002"}}"""
        val msg = json.decodeFromString<WsTickerDeltaMessage>(raw)
        assertNull(msg.data.lastPrice)
        assertEquals("0.0002", msg.data.fundingRate)
    }

    @Test
    fun `a snapshot frame missing a consumed field throws (fail-fast contract)`() {
        // lastPrice omitted from a SNAPSHOT is genuine drift — strict type must reject it.
        val raw = """{"topic":"tickers.BTCUSDT","type":"snapshot","ts":1,"data":{"symbol":"BTCUSDT","price24hPcnt":"0.01","volume24h":"1","fundingRate":"0.0001","openInterest":"1","openInterestValue":"1"}}"""
        assertThrows(Exception::class.java) { json.decodeFromString<WsTickerMessage>(raw) }
    }
}
