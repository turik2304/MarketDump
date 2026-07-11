package com.marketdump.app.backtest

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.ExitKind
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * Legacy-equivalence pins for the v2 Gate-A/B tooling increment:
 *  - `netPnlPercent` with the DEFAULT (null) friction is bit-identical to the pre-increment formula
 *    for every ExitKind and both directions (the byte-identical rail);
 *  - a [ExitRuleBacktestRunner.PerLegFriction] replicating the config values reproduces the default;
 *  - `simulateTimed` returns the SAME Touch as `simulate` plus the resolving candle's CLOSE time.
 */
class ExitCostModelEquivalenceTest {

    private val unusedProvider = object : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> = emptyList()
    }

    private val config = AppConfig.DEFAULT.copy(
        exitBacktestFeeBps = 5.5,
        exitBacktestSlippageBps = 2.0,
        exitBacktestPathInterval = "5",
    )

    private val runner = ExitRuleBacktestRunner(config, unusedProvider)

    /** The pre-increment formula, reproduced verbatim as the equivalence oracle. */
    private fun legacyFormula(direction: SignalDirection, entryPrice: Double, exitPrice: Double, exitKind: ExitKind): Double {
        val slip = config.exitBacktestSlippageBps / 10_000.0
        val entryFeeBps = config.exitBacktestEntryFeeBps ?: config.exitBacktestFeeBps
        val exitFeeBps = when (exitKind) {
            ExitKind.TP -> config.exitBacktestTpFeeBps ?: config.exitBacktestFeeBps
            ExitKind.SL, ExitKind.UNRESOLVED, ExitKind.REVERSAL -> config.exitBacktestSlFeeBps ?: config.exitBacktestFeeBps
        }
        val roundTripFeePct = (entryFeeBps + exitFeeBps) / 10_000.0 * 100.0
        return if (direction == SignalDirection.SHORT) {
            val fillEntry = entryPrice * (1.0 - slip)
            val fillExit = exitPrice * (1.0 + slip)
            (fillEntry - fillExit) / fillEntry * 100.0 - roundTripFeePct
        } else {
            val fillEntry = entryPrice * (1.0 + slip)
            val fillExit = exitPrice * (1.0 - slip)
            (fillExit - fillEntry) / fillEntry * 100.0 - roundTripFeePct
        }
    }

    @Test
    fun `default friction is bit-identical to the legacy formula for every kind and direction`() {
        for (kind in ExitKind.entries) {
            for (dir in listOf(SignalDirection.LONG, SignalDirection.SHORT)) {
                for ((entry, exit) in listOf(100.0 to 103.0, 100.0 to 98.75, 64137.3 to 63000.0)) {
                    assertEquals(
                        legacyFormula(dir, entry, exit, kind),
                        runner.netPnlPercent(dir, entry, exit, kind),
                        0.0, // BIT-identical, not approximately equal
                        "kind=$kind dir=$dir entry=$entry exit=$exit",
                    )
                }
            }
        }
    }

    @Test
    fun `per-leg friction replicating the config reproduces the default result exactly`() {
        val replica = ExitRuleBacktestRunner.PerLegFriction(
            entryFeeBps = 5.5,
            tpFeeBps = 5.5,
            slFeeBps = 5.5,
            entrySlippageBps = 2.0,
            tpSlippageBps = 2.0,
            slSlippageBps = 2.0,
        )
        for (kind in ExitKind.entries) {
            for (dir in listOf(SignalDirection.LONG, SignalDirection.SHORT)) {
                assertEquals(
                    runner.netPnlPercent(dir, 100.0, 102.0, kind),
                    runner.netPnlPercent(dir, 100.0, 102.0, kind, replica),
                    0.0,
                    "kind=$kind dir=$dir",
                )
            }
        }
    }

    @Test
    fun `maker friction with zero entry slippage strictly improves a LONG TP vs taker friction`() {
        val maker = ExitRuleBacktestRunner.PerLegFriction(
            entryFeeBps = 2.0,
            tpFeeBps = 2.0,
            slFeeBps = 5.5,
            entrySlippageBps = 0.0,
            tpSlippageBps = 0.0,
            slSlippageBps = 2.0,
        )
        val makerTp = runner.netPnlPercent(SignalDirection.LONG, 100.0, 102.0, ExitKind.TP, maker)
        val takerTp = runner.netPnlPercent(SignalDirection.LONG, 100.0, 102.0, ExitKind.TP)
        assertTrue(makerTp > takerTp) { "maker TP $makerTp must beat taker TP $takerTp" }
        // The SL leg keeps taker slippage: only fees differ from the default there.
        val makerSl = runner.netPnlPercent(SignalDirection.LONG, 100.0, 99.0, ExitKind.SL, maker)
        val takerSl = runner.netPnlPercent(SignalDirection.LONG, 100.0, 99.0, ExitKind.SL)
        assertTrue(makerSl > takerSl) { "maker entry (no slip, 2bps) must lose less on SL: $makerSl vs $takerSl" }
    }

    // --- simulateTimed ------------------------------------------------------------------------

    private fun pathCandle(startMs: Long, high: Double, low: Double, close: Double) =
        MarketEvent.CandleUpdate(
            id = "p_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = "5",
            open = close,
            high = high,
            low = low,
            close = close,
            volume = 1.0,
            confirmed = true,
        )

    private val fiveMinMs = 5 * 60_000L

    @Test
    fun `simulateTimed resolves the same Touch as simulate and stamps the resolving candle CLOSE`() {
        val plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 98.0, targetPrice = 103.0)
        val path = listOf(
            pathCandle(0L, high = 101.0, low = 99.5, close = 100.5),          // no touch
            pathCandle(fiveMinMs, high = 103.5, low = 100.0, close = 103.0),  // TP touch here
            pathCandle(2 * fiveMinMs, high = 104.0, low = 97.0, close = 97.5),
        )
        val timed = runner.simulateTimed(SignalDirection.LONG, 100.0, plan, path)
        assertTrue(timed.touch is ExitRuleBacktestRunner.Touch.Tp)
        // Outcome knowable only when the touching candle CLOSES: start(5m) + 5m interval.
        assertEquals(fiveMinMs + fiveMinMs, timed.knownAtMs)
        // Delegation: the untimed walk resolves identically.
        assertTrue(runner.simulate(SignalDirection.LONG, 100.0, plan, path) is ExitRuleBacktestRunner.Touch.Tp)
    }

    @Test
    fun `simulateTimed unresolved carries the window-end close time and empty path carries null`() {
        val plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 90.0, targetPrice = 110.0)
        val path = listOf(
            pathCandle(0L, high = 101.0, low = 99.0, close = 100.2),
            pathCandle(fiveMinMs, high = 101.5, low = 99.5, close = 100.8),
        )
        val timed = runner.simulateTimed(SignalDirection.LONG, 100.0, plan, path)
        assertTrue(timed.touch is ExitRuleBacktestRunner.Touch.Unresolved)
        assertEquals(fiveMinMs + fiveMinMs, timed.knownAtMs)
        assertEquals(100.8, (timed.touch as ExitRuleBacktestRunner.Touch.Unresolved).markPrice)

        val empty = runner.simulateTimed(SignalDirection.LONG, 100.0, plan, emptyList())
        assertNull(empty.knownAtMs)
    }

    @Test
    fun `SL-first pessimism is preserved through simulateTimed on a both-touch candle`() {
        val plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 98.0, targetPrice = 102.0)
        val path = listOf(pathCandle(0L, high = 103.0, low = 97.0, close = 100.0)) // touches BOTH
        val timed = runner.simulateTimed(SignalDirection.LONG, 100.0, plan, path)
        assertTrue(timed.touch is ExitRuleBacktestRunner.Touch.Both)
        assertEquals(fiveMinMs, timed.knownAtMs)
        val rt = runner.perTrade(SignalDirection.LONG, 100.0, plan, timed.touch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        assertTrue(rt.netPnlPct < 0.0) { "Both under SL_FIRST must resolve as the loss" }
    }
}
