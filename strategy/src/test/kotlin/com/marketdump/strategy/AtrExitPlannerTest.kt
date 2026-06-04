package com.marketdump.strategy

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisMarketSnapshot
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class AtrExitPlannerTest {

    private fun cfg(
        stopMult: Double = 1.0,
        rr: Double = 2.0,
        minPct: Double = 0.1,
        maxPct: Double = 50.0,
        period: Int = 3,
        interval: String = "60",
    ) = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = interval,
        exitAtrPeriod = period,
        exitAtrStopMultiplier = stopMult,
        exitRewardRiskRatio = rr,
        exitMinStopPercent = minPct,
        exitMaxStopPercent = maxPct,
    )

    private fun candle(idx: Long, close: Double, high: Double, low: Double, confirmed: Boolean = true) =
        MarketEvent.CandleUpdate(
            id = "c$idx",
            timestamp = Instant.fromEpochMilliseconds(idx),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = "60",
            open = close,
            high = high,
            low = low,
            close = close,
            volume = 1.0,
            confirmed = confirmed,
        )

    private fun snapshot(candles: List<MarketEvent.CandleUpdate>, interval: String = "60") =
        AnalysisMarketSnapshot(candlesByInterval = mapOf(interval to candles))

    /** n candles around close 100 with high/low 110/90 ⇒ TR=20 each ⇒ ATR=20 (= 20% of entry 100). */
    private fun flatVolCandles(n: Int = 4, confirmedNewest: Boolean = true) =
        (0 until n).map { i ->
            candle(i.toLong(), close = 100.0, high = 110.0, low = 90.0, confirmed = if (i == n - 1) confirmedNewest else true)
        }

    @Test
    fun `LONG plan derives ATR-based SL below and TP above at the reward-risk ratio`() {
        val plan = AtrExitPlanner(cfg(stopMult = 1.0, rr = 2.0))
            .plan(SignalDirection.LONG, entryPrice = 100.0, snapshot = snapshot(flatVolCandles())) as AtrExitPlanner.Result.Plan
        assertEquals(20.0, plan.atrPercent, 1e-6)
        assertEquals(20.0, plan.stopPercent, 1e-6)
        assertEquals(80.0, plan.stopLossPrice, 1e-6)   // 100 - 20
        assertEquals(140.0, plan.targetPrice, 1e-6)    // 100 + 20*2.0
        assertEquals(2.0, (plan.targetPrice - 100.0) / (100.0 - plan.stopLossPrice), 1e-6)
    }

    @Test
    fun `SHORT plan inverts SL above and TP below`() {
        val plan = AtrExitPlanner(cfg(stopMult = 1.0, rr = 2.0))
            .plan(SignalDirection.SHORT, 100.0, snapshot(flatVolCandles())) as AtrExitPlanner.Result.Plan
        assertEquals(120.0, plan.stopLossPrice, 1e-6)  // 100 + 20
        assertEquals(60.0, plan.targetPrice, 1e-6)     // 100 - 20*2.0
    }

    @Test
    fun `stop percent is clamped to the configured ceiling`() {
        val plan = AtrExitPlanner(cfg(stopMult = 1.0, maxPct = 8.0))
            .plan(SignalDirection.LONG, 100.0, snapshot(flatVolCandles())) as AtrExitPlanner.Result.Plan
        assertEquals(8.0, plan.stopPercent, 1e-6)      // 20% clamped to 8%
        assertEquals(92.0, plan.stopLossPrice, 1e-6)   // 100 - 8
    }

    @Test
    fun `stop percent is clamped to the configured floor`() {
        val plan = AtrExitPlanner(cfg(stopMult = 0.001, minPct = 1.0))
            .plan(SignalDirection.LONG, 100.0, snapshot(flatVolCandles())) as AtrExitPlanner.Result.Plan
        assertEquals(1.0, plan.stopPercent, 1e-6)      // ~0.02% floored to 1%
    }

    @Test
    fun `fewer than period plus one confirmed candles is Unavailable`() {
        val result = AtrExitPlanner(cfg(period = 3))
            .plan(SignalDirection.LONG, 100.0, snapshot(flatVolCandles(n = 3)))
        assertTrue(result is AtrExitPlanner.Result.Unavailable, "expected Unavailable, got $result")
    }

    @Test
    fun `unconfirmed newest candle is excluded from ATR`() {
        val result = AtrExitPlanner(cfg(period = 3))
            .plan(SignalDirection.LONG, 100.0, snapshot(flatVolCandles(n = 4, confirmedNewest = false)))
        assertTrue(result is AtrExitPlanner.Result.Unavailable, "expected Unavailable (newest unconfirmed), got $result")
    }

    @Test
    fun `non-directional, null snapshot, and non-positive entry are Unavailable`() {
        val planner = AtrExitPlanner(cfg())
        assertTrue(planner.plan(SignalDirection.NEUTRAL, 100.0, snapshot(flatVolCandles())) is AtrExitPlanner.Result.Unavailable)
        assertTrue(planner.plan(SignalDirection.LONG, 100.0, null) is AtrExitPlanner.Result.Unavailable)
        assertTrue(planner.plan(SignalDirection.LONG, 0.0, snapshot(flatVolCandles())) is AtrExitPlanner.Result.Unavailable)
    }

    @Test
    fun `atrOf computes the simple-mean true range`() {
        assertEquals(20.0, AtrExitPlanner.atrOf(flatVolCandles(n = 4), period = 3)!!, 1e-6)
        assertTrue(AtrExitPlanner.atrOf(flatVolCandles(n = 2), period = 3) == null)
    }

    @Test
    fun `atrOf Wilder RMA weights older true ranges differently from the simple mean`() {
        // 5 candles (closes all 100) ⇒ true ranges [40, 10, 10, 10]; period 3.
        // SMA(last 3) = 10. Wilder RMA: seed = mean(first 3) = 20, then (20*2 + 10)/3 = 16.667.
        val candles = listOf(
            candle(0, close = 100.0, high = 105.0, low = 95.0),
            candle(1, close = 100.0, high = 120.0, low = 80.0), // TR 40
            candle(2, close = 100.0, high = 105.0, low = 95.0), // TR 10
            candle(3, close = 100.0, high = 105.0, low = 95.0), // TR 10
            candle(4, close = 100.0, high = 105.0, low = 95.0), // TR 10
        )
        assertEquals(10.0, AtrExitPlanner.atrOf(candles, period = 3, estimator = AtrEstimator.SMA)!!, 1e-9)
        assertEquals(50.0 / 3.0, AtrExitPlanner.atrOf(candles, period = 3, estimator = AtrEstimator.WILDER_RMA)!!, 1e-9)
        // Default estimator is SMA → production behavior is byte-unchanged.
        assertEquals(
            AtrExitPlanner.atrOf(candles, period = 3, estimator = AtrEstimator.SMA),
            AtrExitPlanner.atrOf(candles, period = 3),
        )
    }
}
