package com.marketdump.core.model

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class AnalysisMarketSnapshotTest {

    private val json = Json { encodeDefaults = true }

    private fun candle(interval: String, tsMs: Long, close: Double) = MarketEvent.CandleUpdate(
        id = "c-$interval-$tsMs",
        timestamp = Instant.fromEpochMilliseconds(tsMs),
        source = DataSource.BYBIT,
        symbol = "BTCUSDT",
        interval = interval,
        open = close - 1, high = close + 1, low = close - 2, close = close, volume = 10.0,
        confirmed = true,
    )

    @Test
    fun `snapshot round-trips through json (strict)`() {
        val snapshot = AnalysisMarketSnapshot(
            latestPrice = 68000.0,
            candlesByInterval = mapOf(
                "60" to listOf(candle("60", 1_700_000_000_000, 68000.0)),
                "240" to listOf(candle("240", 1_700_000_000_000, 67900.0)),
            ),
            structure = MarketStructure(
                referenceInterval = "240",
                candleCount = 2,
                returnPercent = 1.5,
                trendSlopePercent = 0.2,
                recentHigh = 69000.0,
                recentLow = 67000.0,
                support = 67000.0,
                resistance = 69000.0,
                volatilityPercent = 0.8,
                rangePercent = 3.0,
            ),
        )
        val encoded = json.encodeToString(AnalysisMarketSnapshot.serializer(), snapshot)
        val decoded = json.decodeFromString(AnalysisMarketSnapshot.serializer(), encoded)
        assertEquals(snapshot, decoded)
    }

    @Test
    fun `marketSnapshot defaults to null and context round-trips with a snapshot`() {
        val ctx = AnalysisContext(
            symbol = "BTCUSDT",
            timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000),
            recentEvents = emptyList(),
        )
        assertNull(ctx.marketSnapshot, "marketSnapshot is an additive, defaulted field")

        val withSnap = ctx.copy(marketSnapshot = AnalysisMarketSnapshot(latestPrice = 1.0))
        val decoded = json.decodeFromString(
            AnalysisContext.serializer(),
            json.encodeToString(AnalysisContext.serializer(), withSnap),
        )
        assertEquals(withSnap, decoded)
        assertEquals(1.0, decoded.marketSnapshot?.latestPrice)
    }
}
