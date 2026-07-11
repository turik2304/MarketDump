package com.marketdump.strategy.direction

import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.SignalDirection
import com.marketdump.strategy.TrendDirectionRule
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The source is a thin adapter over [TrendDirectionRule] (whose branches are pinned in
 * TrendDirectionRuleTest); this suite pins the ADAPTER contracts: fail-closed kline fetch,
 * the NoDirection→non_actions persistence shape (entry price only on scoreable vetoes),
 * no fake confidence, and the Directional stamp fields.
 */
class TrendDirectionSourceTest {

    private val symbol = "BTCUSDT"
    private val now = Instant.parse("2026-07-10T12:00:00Z")
    private val fixedClock = object : Clock {
        override fun now(): Instant = now
    }

    private class FakeKlines(
        private val bySymbolInterval: Map<String, List<MarketEvent.CandleUpdate>> = emptyMap(),
        private val throwOn: Set<String> = emptySet(),
    ) : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            if (interval in throwOn) error("boom $interval")
            return bySymbolInterval[interval].orEmpty()
        }
    }

    private fun candles(closes: List<Double>, intervalMs: Long): List<MarketEvent.CandleUpdate> {
        val newestOpen = now.toEpochMilliseconds() - TrendDirectionRule.AVAILABILITY_BUFFER_MS - intervalMs
        return closes.mapIndexed { i, close ->
            MarketEvent.CandleUpdate(
                id = "c$i",
                timestamp = Instant.fromEpochMilliseconds(newestOpen - (closes.size - 1 - i) * intervalMs),
                source = DataSource.BYBIT,
                symbol = symbol,
                interval = "240",
                open = close, high = close + 1, low = close - 1, close = close,
                volume = 1.0,
                confirmed = true,
            )
        }
    }

    private fun ramp(n: Int, start: Double, stepPct: Double): List<Double> {
        var v = start
        return List(n) { v.also { _ -> v *= (1.0 + stepPct / 100.0) } }
    }

    private fun context(price: Double? = 63000.0) = DecisionContext(
        symbol = symbol,
        analysisResults = emptyList(),
        latestEvents = listOfNotNull(
            price?.let {
                MarketEvent.PriceUpdate(
                    id = "px", timestamp = now, source = DataSource.BYBIT,
                    symbol = symbol, price = it, volume24h = 0.0, changePercent24h = 0.0,
                )
            },
        ),
        portfolioBalance = PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0),
        openPositions = emptyList(),
    )

    private fun source(
        config: AppConfig = AppConfig.DEFAULT,
        klines: KlineProvider,
    ) = TrendDirectionSource(config, klines, fixedClock)

    @Test
    fun `up ramp resolves a LONG Directional with slope evidence and no fake confidence semantics`() = runTest {
        val src = source(
            klines = FakeKlines(mapOf("240" to candles(ramp(16, 100.0, 0.5), TrendDirectionRule.FOUR_HOUR_INTERVAL_MS))),
        )
        val r = src.resolve(context())
        val d = r as? DirectionResolution.Directional ?: fail("expected Directional, got $r")
        assertEquals(SignalDirection.LONG, d.direction)
        assertEquals(DirectionSourceKind.TREND, d.source)
        assertNull(d.consensusRatio, "single-rule source must not fabricate a consensus ratio")
        assertNotNull(d.featureAsOfMs, "trend source must stamp its as-of instant")
        assertTrue(d.reversalEligible, "floor passed ⇒ the trend reversal bar passed")
        assertNotNull(d.evidence[TrendDirectionSource.EVIDENCE_SLOPE_4H])
        assertEquals(d.score, d.evidence[TrendDirectionSource.EVIDENCE_SLOPE_4H]?.let { kotlin.math.abs(it) })
        assertTrue(TrendDirectionSource.RULE_4H in d.ruleIds)
    }

    @Test
    fun `kline fetch failure fails CLOSED to insufficient history with NO entry price`() = runTest {
        val src = source(klines = FakeKlines(throwOn = setOf("240")))
        val r = src.resolve(context())
        val nd = r as? DirectionResolution.NoDirection ?: fail("expected NoDirection, got $r")
        assertEquals(TrendDirectionRule.NoDirectionReason.INSUFFICIENT_HISTORY.wire, nd.reason)
        assertNull(nd.hypotheticalEntryPrice, "no counterfactual to score ⇒ worker must not persist a non_action")
        assertNull(nd.consideredDirection)
        assertNull(nd.score, "trend never fabricates a confidence")
    }

    @Test
    fun `floor veto is a scoreable rejection — pre-veto direction plus entry price carried`() = runTest {
        val src = source(
            config = AppConfig(trendMinAbsSlopePct = 5.0), // far above the tiny ramp's slope
            klines = FakeKlines(mapOf("240" to candles(ramp(16, 100.0, 0.05), TrendDirectionRule.FOUR_HOUR_INTERVAL_MS))),
        )
        val r = src.resolve(context(price = 63123.0))
        val nd = r as? DirectionResolution.NoDirection ?: fail("expected NoDirection, got $r")
        assertEquals(TrendDirectionRule.NoDirectionReason.BELOW_SLOPE_FLOOR.wire, nd.reason)
        assertEquals(SignalDirection.LONG, nd.consideredDirection, "pre-veto 4h direction must be carried")
        assertEquals(63123.0, nd.hypotheticalEntryPrice)
        assertNull(nd.score)
        assertNotNull(nd.evidence[TrendDirectionSource.EVIDENCE_SLOPE_4H])
    }
}
