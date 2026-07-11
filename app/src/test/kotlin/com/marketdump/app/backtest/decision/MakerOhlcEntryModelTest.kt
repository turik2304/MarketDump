package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.time.Instant

/**
 * Pinned-adapter scenarios via the PURE [MakerOhlcEntryModel.classify] walk: pre-signal seed
 * requirement, N+1 quote activation, penetration depths, chase-from-signal, earliest-terminal
 * selection, shared-policy timeout/re-quote transitions, and the round-9 data-loss taxonomy
 * (missing seed / gap / truncation are EXCLUSIONS, never policy abandons).
 */
class MakerOhlcEntryModelTest {

    private val minuteMs = 60_000L
    private val hourMs = 3_600_000L

    private fun candle(startMs: Long, interval: String, open: Double, high: Double, low: Double, close: Double) =
        MarketEvent.CandleUpdate(
            id = "c_${interval}_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = interval,
            open = open, high = high, low = low, close = close,
            volume = 1.0,
            confirmed = true,
        )

    /** Signal at t=100h. ATR world: flat hourly 99..101 → ATR=2. Path: rising 5m so a LONG fill TPs. */
    private val signalMs = 100 * hourMs
    private val cAtr = (90..110).map { h -> candle(h * hourMs, "60", 100.0, 101.0, 99.0, 100.0) }
    private val cPath = (0 until 24 * 12).map { i ->
        val start = signalMs + i * 5 * minuteMs
        val base = 99.6 + i * 0.05
        candle(start, "5", base, base + 0.2, base - 0.2, base + 0.1)
    }

    private fun neutral(startMs: Long) = candle(startMs, "1", 100.0, 100.2, 99.9, 100.0)

    /** The REQUIRED pre-signal seed candle (close 100.0 ⇒ LONG quote 99.5 at tick 0.5, spread 1). */
    private fun seed() = neutral(signalMs - minuteMs)

    /** [post] candles start AT the signal; contiguous neutral padding through [totalPostMinutes]. */
    private fun window(vararg post: MarketEvent.CandleUpdate, totalPostMinutes: Int = 0): List<MarketEvent.CandleUpdate> {
        val out = mutableListOf(seed())
        out += post
        var next = (out.lastOrNull()?.timestamp?.toEpochMilliseconds() ?: (signalMs - minuteMs)) + minuteMs
        while (out.size - 1 < totalPostMinutes) {
            out += neutral(next)
            next += minuteMs
        }
        return out
    }

    private fun provider(minute: List<MarketEvent.CandleUpdate>) = object : KlineProvider {
        override suspend fun getKlines(
            symbol: String, interval: String, limit: Int, category: String, startTimeMs: Long?, endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            val series = when (interval) {
                "60" -> cAtr
                "5" -> cPath
                "1" -> minute
                else -> emptyList()
            }
            return series.filter { c ->
                (startTimeMs == null || c.timestamp.toEpochMilliseconds() >= startTimeMs) &&
                    (endTimeMs == null || c.timestamp.toEpochMilliseconds() <= endTimeMs)
            }.takeLast(limit)
        }
    }

    private val config = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = "60",
        exitBacktestPathInterval = "5",
        exitAtrPeriod = 2,
        exitAtrStopMultiplier = 1.0,
        exitRewardRiskRatio = 2.0,
        exitMinStopPercent = 0.0001,
        exitMaxStopPercent = 100.0,
        exitBacktestFeeBps = 5.5,
        exitBacktestSlippageBps = 2.0,
    )

    private fun args(timeoutSec: Long = 60, maxRequotes: Int = 3, maxChaseBps: Double = 25.0, maxAgeSec: Long = 900) =
        MakerFillReplayRunner.Args(
            prediction = "adapter scenarios",
            horizonHours = 48,
            cohortFromMs = 0,
            cohortThroughMs = signalMs + hourMs,
            cutoffMs = signalMs + 30 * hourMs,
            trendVariant = TrendVariant.FOUR_HOUR,
            trendFloor = 0.0,
            tickSizes = mapOf("BTCUSDT" to BigDecimal("0.5")),
            quoteTimeoutSeconds = timeoutSec,
            maxRequotes = maxRequotes,
            maxChaseBps = maxChaseBps,
            maxSignalAgeSeconds = maxAgeSec,
            profile = ChronologicalReplaySimulator.ChronoProfile(
                cycleMinutes = 120, cooldownMinutes = 60,
                antiWhipsawEnabled = true, antiWhipsawStopCountThreshold = 3,
                antiWhipsawLookbackCycles = 4, antiWhipsawCooldownCycles = 2,
                maxDailyLossPercent = 3.0, maxWeeklyLossPercent = 7.0, maxRiskPerTradePercent = 1.0,
                reversalShadowMode = true,
            ),
            profileEcho = "synthetic",
        )

    private val friction = ExitRuleBacktestRunner.PerLegFriction(2.0, 2.0, 5.5, 0.0, 0.0, 2.0)

    private fun point() = ReplayForwardSimulator.PreparedPoint(
        pointKey = "cyc:BTCUSDT",
        symbol = "BTCUSDT",
        signalTimeMs = signalMs,
        utcDay = signalMs / 86_400_000L,
        entryPrice = 100.0,
        entryOpenAtMs = signalMs,
        long = null, short = null, skippedReason = null,
    )

    private suspend fun model(
        minute: List<MarketEvent.CandleUpdate>,
        a: MakerFillReplayRunner.Args = args(),
        pen: Int = 0,
        spread: Int = MakerFillReplayRunner.SPREAD_TICKS_PRIMARY,
    ): MakerOhlcEntryModel {
        val exit = ExitRuleBacktestRunner(config, provider(minute))
        val forward = ReplayForwardSimulator(exit, config, a.horizonHours, a.cutoffMs)
        forward.prepareSymbol("BTCUSDT", signalMs, signalMs)
        return MakerOhlcEntryModel(forward, mapOf("BTCUSDT" to minute), mapOf("cyc:BTCUSDT" to 100.0), a, pen, spread, friction)
    }

    // Signal price 100.0, tick 0.5, spread 1: seed close 100.0 ⇒ bid_proxy = 99.5, quote = min(100, 99.5) = 99.5.

    @Test
    fun `a window without the preceding seed candle is DATA LOSS, not a delayed quote`() = runTest {
        // First candle STARTS at the signal — no pre-signal seed exists.
        val minute = (0..16).map { i -> neutral(signalMs + i * minuteMs) }
        val cls = model(minute).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.DataLoss)
        assertEquals("missing_seed_candle", (cls as MakerOhlcEntryModel.AttemptClassification.DataLoss).reason)
    }

    @Test
    fun `the quote from the pre-signal seed is ACTIVE from the first post-signal candle`() = runTest {
        // Post candle 0 dips to 99.4 ≤ quote 99.5 → fills IMMEDIATELY (no wasted seed minute).
        val minute = window(candle(signalMs, "1", 100.0, 100.1, 99.4, 99.9))
        val cls = model(minute).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.Filled) { "$cls" }
        // Fill knowable at THAT candle's close = signal + 1min.
        assertEquals(signalMs + minuteMs, (cls as MakerOhlcEntryModel.AttemptClassification.Filled).fillKnownAtMs)
    }

    @Test
    fun `1-tick penetration requires trading THROUGH the quote`() = runTest {
        val bareTouch = window(candle(signalMs, "1", 100.0, 100.1, 99.4, 99.9), totalPostMinutes = 16)
        val cls = model(bareTouch, pen = 1).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.PolicyAbandon) { "bare touch must not fill at 1-tick: $cls" }
        val deeper = window(candle(signalMs, "1", 100.0, 100.1, 98.9, 99.5))
        assertTrue(model(deeper, pen = 1).classify(point(), SignalDirection.LONG) is MakerOhlcEntryModel.AttemptClassification.Filled)
    }

    @Test
    fun `chase guard measures adverse movement from the ORIGINAL signal and terminates at candle start`() = runTest {
        // Post candle 0 closes 100.6 (+60bps vs signal 100): the breach is knowable when candle 1
        // OPENS — terminal at candle 1's start, not its close.
        val minute = window(
            candle(signalMs, "1", 100.0, 100.7, 100.0, 100.6),
            candle(signalMs + minuteMs, "1", 100.6, 100.9, 100.5, 100.8),
        )
        val cls = model(minute, args(maxChaseBps = 25.0)).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.PolicyAbandon)
        val pa = cls as MakerOhlcEntryModel.AttemptClassification.PolicyAbandon
        assertEquals("chase_exceeded", pa.reason)
        assertEquals(signalMs + minuteMs, pa.terminalMs)
    }

    @Test
    fun `timeout re-quotes via the shared policy and exhausts deterministically`() = runTest {
        // Never dips; timeout 60s (1 candle/quote), maxRequotes 1 ⇒ quote → requote → exhausted.
        val minute = window(totalPostMinutes = 6)
        val cls = model(minute, args(timeoutSec = 60, maxRequotes = 1)).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.PolicyAbandon)
        assertEquals("requotes_exhausted", (cls as MakerOhlcEntryModel.AttemptClassification.PolicyAbandon).reason)
    }

    @Test
    fun `signal age expires at the exact clock deadline (plus 1ms for the strict comparison)`() = runTest {
        val minute = window(totalPostMinutes = 16)
        val cls = model(minute, args(maxAgeSec = 300, maxRequotes = 99)).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.PolicyAbandon)
        val pa = cls as MakerOhlcEntryModel.AttemptClassification.PolicyAbandon
        assertEquals("signal_age", pa.reason)
        assertEquals(signalMs + 300_000L + 1, pa.terminalMs)
    }

    @Test
    fun `a gap REACHED by the walk is DATA LOSS - a gap beyond the terminal is irrelevant`() = runTest {
        // Hole after post-candle 1; with maxRequotes 99 nothing terminates first → gap reached = data loss.
        val gapped = listOf(
            seed(),
            neutral(signalMs),
            neutral(signalMs + minuteMs),
            neutral(signalMs + 5 * minuteMs), // 3-minute hole
        )
        val cls = model(gapped, args(maxRequotes = 99)).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.DataLoss)
        assertEquals("minute_window_gap", (cls as MakerOhlcEntryModel.AttemptClassification.DataLoss).reason)

        // SAME hole, but a fill terminates the walk at post-candle 0 → the gap never matters.
        val filledBeforeGap = listOf(
            seed(),
            candle(signalMs, "1", 100.0, 100.1, 99.4, 99.9),
            neutral(signalMs + minuteMs),
            neutral(signalMs + 5 * minuteMs),
        )
        assertTrue(
            model(filledBeforeGap, args(maxRequotes = 99)).classify(point(), SignalDirection.LONG)
                is MakerOhlcEntryModel.AttemptClassification.Filled,
        )
    }

    @Test
    fun `a window that runs out BEFORE any policy terminal is truncated DATA LOSS`() = runTest {
        // 3 post candles; timeout 60/maxRequotes 3 needs 4 unfilled candles to exhaust → truncation first.
        val minute = window(totalPostMinutes = 3)
        val cls = model(minute, args(timeoutSec = 60, maxRequotes = 3)).classify(point(), SignalDirection.LONG)
        assertTrue(cls is MakerOhlcEntryModel.AttemptClassification.DataLoss)
        assertEquals("minute_window_truncated", (cls as MakerOhlcEntryModel.AttemptClassification.DataLoss).reason)
    }

    @Test
    fun `classify is pure - no attempted or delay state is mutated by a dry screening run`() = runTest {
        val m = model(window(totalPostMinutes = 3))
        m.classify(point(), SignalDirection.LONG)
        assertTrue(m.attempted.isEmpty())
        assertTrue(m.fillDelaysMs.isEmpty())
    }

    @Test
    fun `non-60s-multiple timeout is refused at Args construction`() {
        assertThrows(IllegalArgumentException::class.java) { args(timeoutSec = 90) }
    }
}
