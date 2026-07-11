package com.marketdump.app

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class AnalysisContextBuilderTest {

    private val symbol = "BTCUSDT"
    private val t0 = Instant.fromEpochMilliseconds(1_700_000_000_000)

    private fun candle(interval: String, tsMs: Long, close: Double) = MarketEvent.CandleUpdate(
        id = "c-$interval-$tsMs", timestamp = Instant.fromEpochMilliseconds(tsMs), source = DataSource.BYBIT,
        symbol = symbol, interval = interval, open = close, high = close + 1, low = close - 1,
        close = close, volume = 5.0, confirmed = true,
    )

    private class MapKlineProvider(
        private val byInterval: Map<String, List<MarketEvent.CandleUpdate>>,
    ) : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ) = byInterval[interval] ?: emptyList()
    }

    private class FakeRepo(private val byType: Map<MarketEventType, List<MarketEvent>>) : MarketEventRepository {
        override suspend fun save(event: MarketEvent) = Unit
        override suspend fun saveAll(events: List<MarketEvent>) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<MarketEvent> = emptyList()
        override suspend fun findRecentByType(symbol: String, eventType: MarketEventType, limit: Int): List<MarketEvent> =
            byType[eventType].orEmpty().take(limit)
        override suspend fun findBetween(symbol: String, from: Instant, to: Instant, limit: Int): List<MarketEvent> = emptyList()
    }

    private fun builder(repo: MarketEventRepository, klines: KlineProvider) =
        AnalysisContextBuilder(repo, klines, AppConfig.DEFAULT, clock = { t0 })

    @Test
    fun `populates candles and computes structure from the longest available timeframe`() = runTest {
        val klines = MapKlineProvider(
            mapOf(
                "60" to listOf(candle("60", 1_700_000_000_000, 100.0), candle("60", 1_700_000_600_000, 110.0)),
                "240" to listOf(candle("240", 1_700_000_000_000, 100.0), candle("240", 1_700_000_900_000, 120.0)),
            ),
        )
        val inputs = builder(FakeRepo(emptyMap()), klines).build(symbol, emptyList(), null, emptyList(), "cyc")

        val snap = inputs.context.marketSnapshot!!
        assertTrue(snap.candlesByInterval.containsKey("60"))
        assertTrue(snap.candlesByInterval.containsKey("240"))
        assertEquals("240", snap.structure?.referenceInterval, "structure uses the longest available timeframe")
        assertTrue(inputs.hasMarketData)
    }

    @Test
    fun `curates recentEvents to news and social only — never the raw price-tick dump`() = runTest {
        val news = MarketEvent.NewsSignal(
            id = "n1", timestamp = t0, source = DataSource.TELEGRAM, title = "t", content = "c", symbols = listOf(symbol),
        )
        val price = MarketEvent.PriceUpdate(
            id = "p1", timestamp = t0, source = DataSource.BYBIT, symbol = symbol, price = 100.0, volume24h = 1.0, changePercent24h = 0.0,
        )
        val repo = FakeRepo(
            mapOf(
                MarketEventType.NEWS_SIGNAL to listOf(news),
                MarketEventType.PRICE_UPDATE to listOf(price),
            ),
        )
        val inputs = builder(repo, MapKlineProvider(emptyMap())).build(symbol, emptyList(), null, emptyList(), "cyc")

        assertTrue(
            inputs.context.recentEvents.all { it is MarketEvent.NewsSignal || it is MarketEvent.SocialMetric },
            "recentEvents carry only qualitative signals, not the price-tick firehose",
        )
        assertTrue(inputs.context.recentEvents.contains(news))
        assertFalse(inputs.context.recentEvents.contains(price))
        // The real price tick still drives entry pricing via the snapshot + decisionEvents.
        assertEquals(100.0, inputs.context.marketSnapshot?.latestPrice)
        assertTrue(inputs.decisionEvents.any { it is MarketEvent.PriceUpdate })
    }

    @Test
    fun `synthesizes a transient price from the newest candle when no tick exists`() = runTest {
        val klines = MapKlineProvider(
            mapOf("1" to listOf(candle("1", 1_700_000_000_000, 50.0), candle("1", 1_700_000_060_000, 55.0))),
        )
        val inputs = builder(FakeRepo(emptyMap()), klines).build(symbol, emptyList(), null, emptyList(), "cyc")

        assertEquals(55.0, inputs.context.marketSnapshot?.latestPrice, "latest price falls back to newest 1m close")
        val synthetic = inputs.decisionEvents.filterIsInstance<MarketEvent.PriceUpdate>().single()
        assertEquals(55.0, synthetic.price)
        assertEquals(DataSource.INTERNAL, synthetic.source, "synthetic tick is INTERNAL (non-persisted)")
    }

    @Test
    fun `hasMarketData is false and decisionEvents empty when nothing is available`() = runTest {
        val inputs = builder(FakeRepo(emptyMap()), MapKlineProvider(emptyMap())).build(symbol, emptyList(), null, emptyList(), "cyc")
        assertFalse(inputs.hasMarketData)
        assertTrue(inputs.decisionEvents.isEmpty())
    }

    /** Records which event types were queried — the santiment gate must prevent the QUERY, not just empty the result. */
    private class QueryRecordingRepo(private val byType: Map<MarketEventType, List<MarketEvent>>) : MarketEventRepository {
        val queriedTypes = mutableListOf<MarketEventType>()
        override suspend fun save(event: MarketEvent) = Unit
        override suspend fun saveAll(events: List<MarketEvent>) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<MarketEvent> = emptyList()
        override suspend fun findRecentByType(symbol: String, eventType: MarketEventType, limit: Int): List<MarketEvent> {
            queriedTypes.add(eventType)
            return byType[eventType].orEmpty().take(limit)
        }
        override suspend fun findBetween(symbol: String, from: Instant, to: Instant, limit: Int): List<MarketEvent> = emptyList()
    }

    @Test
    fun `santimentEnabled=false - the ON_CHAIN query is NEVER issued and on-chain cannot satisfy hasMarketData`() = runTest {
        val onChain = MarketEvent.OnChainMetric(
            id = "oc-1", timestamp = t0, source = DataSource.SANTIMENT, symbol = symbol,
            metricName = "mvrv", value = 1.2, metadata = emptyMap(),
        )
        val repo = QueryRecordingRepo(mapOf(MarketEventType.ON_CHAIN_METRIC to listOf(onChain)))
        val cfg = AppConfig.DEFAULT.copy(santimentEnabled = false)
        val inputs = AnalysisContextBuilder(repo, MapKlineProvider(emptyMap()), cfg, clock = { t0 })
            .build(symbol, emptyList(), null, emptyList(), "cyc")

        assertFalse(MarketEventType.ON_CHAIN_METRIC in repo.queriedTypes) {
            "disabled santiment must never QUERY on-chain history (zombie stale rows): ${repo.queriedTypes}"
        }
        assertTrue(inputs.context.marketSnapshot?.onChainRecent.orEmpty().isEmpty())
        // With no other data, on-chain rows (present in the DB!) must not keep hasMarketData alive.
        assertFalse(inputs.hasMarketData)
    }

    @Test
    fun `santimentEnabled=true still queries on-chain (dark default unchanged)`() = runTest {
        val repo = QueryRecordingRepo(emptyMap())
        AnalysisContextBuilder(repo, MapKlineProvider(emptyMap()), AppConfig.DEFAULT, clock = { t0 })
            .build(symbol, emptyList(), null, emptyList(), "cyc")
        assertTrue(MarketEventType.ON_CHAIN_METRIC in repo.queriedTypes)
    }
}
