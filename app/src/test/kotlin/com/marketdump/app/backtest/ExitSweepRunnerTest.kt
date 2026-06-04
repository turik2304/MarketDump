package com.marketdump.app.backtest

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class ExitSweepRunnerTest {

    // Incumbent (60 / 14 / 1.25 / 1.6) is itself a grid point ⇒ part of the 600-candidate grid.
    // Large analysisCycleIntervalMinutes ⇒ wide entry stride ⇒ sparse entries ⇒ fast test.
    private fun cfg() = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = "60",
        exitAtrPeriod = 14,
        exitAtrStopMultiplier = 1.25,
        exitRewardRiskRatio = 1.6,
        exitMinStopPercent = 0.0001,
        exitMaxStopPercent = 100.0,
        exitBacktestPathInterval = "5",
        exitBacktestFeeBps = 5.5,
        exitBacktestSlippageBps = 2.0,
        exitBacktestLookbackDays = 2,
        analysisCycleIntervalMinutes = 1440,
    )

    private val nowMs = 30L * 24 * 60 * 60 * 1000 // fixed ⇒ deterministic window

    @Test
    fun `sweep evaluates the full 600-candidate grid and is grid-only mechanics`() = runTest {
        val report = ExitSweepRunner(cfg(), CountingGenProvider()).run(listOf("BTCUSDT"), nowMs)

        assertEquals(600, report.candidateCount, "3 intervals × 4 periods × 5 mults × 5 rrs × 2 estimators")
        assertEquals(599, report.proposals.size, "incumbent is excluded from the proposal list")
        assertFalse(report.signalConditioned, "grid entries only")
        assertFalse(report.fullGate, "grid-only ⇒ never ADR-006 §4.4-eligible")
        val rendered = report.render()
        assertTrue(rendered.contains("MECHANICS-ONLY"), "must loudly mark mechanics-only")
        assertTrue(rendered.contains("candidates=600"))
    }

    @Test
    fun `proposals are ranked by avg-R descending`() = runTest {
        val report = ExitSweepRunner(cfg(), CountingGenProvider()).run(listOf("BTCUSDT"), nowMs)
        val avgRs = report.proposals.map { it.stats.avgR }
        assertEquals(avgRs.sortedDescending(), avgRs)
    }

    @Test
    fun `paired CI is computed only within the incumbent interval-period cell`() = runTest {
        val report = ExitSweepRunner(cfg(), CountingGenProvider()).run(listOf("BTCUSDT"), nowMs)
        val sameCell = report.proposals.filter { it.sameCellAsIncumbent }
        val otherCell = report.proposals.filter { !it.sameCellAsIncumbent }
        assertTrue(sameCell.isNotEmpty() && otherCell.isNotEmpty(), "fixture must exercise both")
        assertTrue(sameCell.all { it.ci != null }, "same-cell candidates get a paired Δ-CI (shared entries)")
        assertTrue(otherCell.all { it.ci == null }, "cross-cell candidates have no paired CI (different entries)")
    }

    @Test
    fun `bootstrap is deterministic — two runs render identically`() = runTest {
        val a = ExitSweepRunner(cfg(), CountingGenProvider()).run(listOf("BTCUSDT"), nowMs).render()
        val b = ExitSweepRunner(cfg(), CountingGenProvider()).run(listOf("BTCUSDT"), nowMs).render()
        assertEquals(a, b, "fixed bootstrap seed + fixed nowMs ⇒ byte-identical report")
    }

    @Test
    fun `klines are fetched once per symbol-interval, not per candidate`() = runTest {
        val provider = CountingGenProvider()
        ExitSweepRunner(cfg(), provider).run(listOf("BTCUSDT"), nowMs)
        // 1 symbol × (1 path interval + 3 ATR intervals), each a single page over these small windows.
        assertTrue(provider.calls in 1..12, "expected a handful of fetches, got ${provider.calls} (per-candidate refetch would be ~600×)")
    }

    /**
     * Deterministic confirmed candles at the interval cadence with a VARYING true range (so Wilder-RMA
     * and SMA diverge), honoring [startTimeMs]/[endTimeMs]/[limit] exactly like the real provider.
     */
    private class CountingGenProvider : KlineProvider {
        var calls = 0
            private set

        override suspend fun getKlines(
            symbol: String, interval: String, limit: Int, category: String,
            startTimeMs: Long?, endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            calls++
            val intervalMs = (interval.toLongOrNull() ?: return emptyList()) * 60_000L
            val start = startTimeMs ?: 0L
            val end = endTimeMs ?: start
            if (end < start) return emptyList()
            val out = ArrayList<MarketEvent.CandleUpdate>()
            var t = (start / intervalMs) * intervalMs
            if (t < start) t += intervalMs
            while (t <= end) {
                val k = t / intervalMs
                val range = 2.0 + (k % 11).toDouble() // varying TR ⇒ RMA != SMA
                out += MarketEvent.CandleUpdate(
                    id = "g_${interval}_$t",
                    timestamp = Instant.fromEpochMilliseconds(t),
                    source = DataSource.BYBIT,
                    symbol = symbol,
                    interval = interval,
                    open = 100.0,
                    high = 100.0 + range / 2.0,
                    low = 100.0 - range / 2.0,
                    close = 100.0,
                    volume = 1.0,
                    confirmed = true,
                )
                t += intervalMs
            }
            return out.takeLast(limit)
        }
    }
}
