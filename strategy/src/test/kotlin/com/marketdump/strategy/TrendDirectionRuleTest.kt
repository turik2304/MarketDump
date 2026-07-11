package com.marketdump.strategy

import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.time.Instant

/**
 * Pins the shared trend primitive (v2): windowing (confirmation + 60s availability buffer),
 * the 14-candle least-squares slope, sign→direction, floor veto, and the daily-agreement
 * variant. PARITY contract: `slopePercent` here is the SAME function the replay harness
 * (`ReplayFeatures.trendSlopePercent`) delegates to — the parity test recomputes the
 * least-squares slope independently and must match to 1e-12.
 */
class TrendDirectionRuleTest {

    private val fourHourMs = TrendDirectionRule.FOUR_HOUR_INTERVAL_MS
    private val dailyMs = TrendDirectionRule.DAILY_INTERVAL_MS

    /** [closes].size candles, oldest→newest, each closing well before [asOf] (confirmed). */
    private fun candles(
        closes: List<Double>,
        intervalMs: Long,
        asOf: Long,
        confirmed: Boolean = true,
    ): List<MarketEvent.CandleUpdate> {
        // Newest candle CLOSES exactly at (asOf - buffer): open = close-time - interval.
        val newestOpen = asOf - TrendDirectionRule.AVAILABILITY_BUFFER_MS - intervalMs
        return closes.mapIndexed { i, close ->
            val open = newestOpen - (closes.size - 1 - i) * intervalMs
            MarketEvent.CandleUpdate(
                id = "c$i",
                timestamp = Instant.fromEpochMilliseconds(open),
                source = DataSource.BYBIT,
                symbol = "BTCUSDT",
                interval = if (intervalMs == fourHourMs) "240" else "D",
                open = close,
                high = close + 1.0,
                low = close - 1.0,
                close = close,
                volume = 100.0,
                confirmed = confirmed,
            )
        }
    }

    private val asOf = 1_800_000_000_000L

    private fun ramp(n: Int, start: Double, stepPct: Double): List<Double> {
        var v = start
        return List(n) { v.also { _ -> v *= (1.0 + stepPct / 100.0) } }
    }

    // --- slope math parity (the replay harness delegates to this exact function) ---

    @Test
    fun `slopePercent matches an independent least-squares computation`() {
        val closes = listOf(100.0, 101.3, 99.8, 102.6, 103.1, 102.2, 104.9, 105.4, 104.1, 106.8, 107.2, 106.1, 108.4, 109.0)
        val cs = candles(closes, fourHourMs, asOf)
        val got = TrendDirectionRule.slopePercent(cs, TrendDirectionRule.SLOPE_WINDOW)
        assertNotNull(got)

        // Independent recomputation (textbook least squares on index vs close).
        val n = closes.size
        val meanX = (n - 1) / 2.0
        val meanY = closes.average()
        var cov = 0.0
        var varX = 0.0
        for (i in closes.indices) {
            cov += (i - meanX) * (closes[i] - meanY)
            varX += (i - meanX) * (i - meanX)
        }
        val expected = (cov / varX) / meanY * 100.0
        assertTrue(abs(got!! - expected) < 1e-12, "slope $got != independent $expected")
    }

    @Test
    fun `slopePercent null when fewer than window candles`() {
        val cs = candles(ramp(TrendDirectionRule.SLOPE_WINDOW - 1, 100.0, 0.5), fourHourMs, asOf)
        assertNull(TrendDirectionRule.slopePercent(cs, TrendDirectionRule.SLOPE_WINDOW))
    }

    // --- windowing (usableCandles) ---

    @Test
    fun `usableCandles drops unconfirmed and not-yet-closed candles and sorts oldest first`() {
        val confirmedOld = candles(ramp(14, 100.0, 0.5), fourHourMs, asOf)
        // A forming candle: opens right at asOf - interval (closes AFTER the buffer cut).
        val forming = confirmedOld.last().copy(
            id = "forming",
            timestamp = Instant.fromEpochMilliseconds(asOf - fourHourMs),
            confirmed = true,
        )
        // A confirmed=false duplicate of an old candle.
        val unconfirmed = confirmedOld.first().copy(id = "unconf", confirmed = false)
        val shuffled = (confirmedOld + forming + unconfirmed).shuffled(kotlin.random.Random(42))

        val usable = TrendDirectionRule.usableCandles(shuffled, fourHourMs, asOf)
        assertEquals(confirmedOld.size, usable.size, "forming + unconfirmed must be dropped")
        assertEquals(
            confirmedOld.map { it.timestamp },
            usable.map { it.timestamp },
            "must be sorted oldest→newest",
        )
    }

    // --- evaluate: branches ---

    @Test
    fun `up ramp resolves LONG with positive slope`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, 0.5), fourHourMs, asOf),
            emptyList(),
            asOf,
            TrendVariant.FOUR_HOUR,
            minAbsSlopePct = 0.0,
        )
        assertEquals(SignalDirection.LONG, e.direction)
        assertNull(e.reason)
        assertTrue(e.slope4hPct!! > 0.0)
        assertNull(e.slope1dPct, "FOUR_HOUR variant must not consult daily candles")
    }

    @Test
    fun `down ramp resolves SHORT`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, -0.5), fourHourMs, asOf),
            emptyList(),
            asOf,
            TrendVariant.FOUR_HOUR,
            minAbsSlopePct = 0.0,
        )
        assertEquals(SignalDirection.SHORT, e.direction)
        assertTrue(e.slope4hPct!! < 0.0)
    }

    @Test
    fun `insufficient history reports reason with no slope`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(5, 100.0, 0.5), fourHourMs, asOf),
            emptyList(),
            asOf,
            TrendVariant.FOUR_HOUR,
            minAbsSlopePct = 0.0,
        )
        assertNull(e.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.INSUFFICIENT_HISTORY, e.reason)
    }

    @Test
    fun `exactly flat closes report EXACT_FLAT carrying the zero slope`() {
        val e = TrendDirectionRule.evaluate(
            candles(List(14) { 100.0 }, fourHourMs, asOf),
            emptyList(),
            asOf,
            TrendVariant.FOUR_HOUR,
            minAbsSlopePct = 0.0,
        )
        assertNull(e.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.EXACT_FLAT, e.reason)
        assertEquals(0.0, e.slope4hPct)
    }

    @Test
    fun `slope below floor is vetoed but carries the pre-veto slope for restraint persistence`() {
        val cs = candles(ramp(14, 100.0, 0.01), fourHourMs, asOf) // tiny up-drift
        val unfloored = TrendDirectionRule.evaluate(cs, emptyList(), asOf, TrendVariant.FOUR_HOUR, 0.0)
        assertEquals(SignalDirection.LONG, unfloored.direction, "sanity: passes with no floor")

        val floored = TrendDirectionRule.evaluate(cs, emptyList(), asOf, TrendVariant.FOUR_HOUR, minAbsSlopePct = 1.0)
        assertNull(floored.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.BELOW_SLOPE_FLOOR, floored.reason)
        assertEquals(unfloored.slope4hPct, floored.slope4hPct, "pre-veto slope must survive the veto")
        assertEquals(SignalDirection.LONG, TrendDirectionRule.directionOf(floored.slope4hPct), "considered direction derivable")
    }

    // --- daily-agreement variant ---

    @Test
    fun `agreement variant passes when 4h and 1d agree`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, 0.5), fourHourMs, asOf),
            candles(ramp(14, 100.0, 1.0), dailyMs, asOf),
            asOf,
            TrendVariant.FOUR_HOUR_DAILY_AGREEMENT,
            minAbsSlopePct = 0.0,
        )
        assertEquals(SignalDirection.LONG, e.direction)
        assertTrue(e.slope1dPct!! > 0.0)
    }

    @Test
    fun `agreement variant vetoes when 1d disagrees`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, 0.5), fourHourMs, asOf),
            candles(ramp(14, 100.0, -1.0), dailyMs, asOf),
            asOf,
            TrendVariant.FOUR_HOUR_DAILY_AGREEMENT,
            minAbsSlopePct = 0.0,
        )
        assertNull(e.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.DAILY_DISAGREEMENT, e.reason)
    }

    @Test
    fun `agreement variant vetoes when 1d is exactly flat — flat daily does not confirm`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, 0.5), fourHourMs, asOf),
            candles(List(14) { 100.0 }, dailyMs, asOf),
            asOf,
            TrendVariant.FOUR_HOUR_DAILY_AGREEMENT,
            minAbsSlopePct = 0.0,
        )
        assertNull(e.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.DAILY_DISAGREEMENT, e.reason)
    }

    @Test
    fun `agreement variant reports insufficient history when 1d candles missing`() {
        val e = TrendDirectionRule.evaluate(
            candles(ramp(14, 100.0, 0.5), fourHourMs, asOf),
            emptyList(),
            asOf,
            TrendVariant.FOUR_HOUR_DAILY_AGREEMENT,
            minAbsSlopePct = 0.0,
        )
        assertNull(e.direction)
        assertEquals(TrendDirectionRule.NoDirectionReason.INSUFFICIENT_HISTORY, e.reason)
        assertNotNull(e.slope4hPct, "4h slope was computable and must be carried")
    }

    // --- contracts ---

    @Test
    fun `directionOf maps sign and never coerces flat or null`() {
        assertEquals(SignalDirection.LONG, TrendDirectionRule.directionOf(0.001))
        assertEquals(SignalDirection.SHORT, TrendDirectionRule.directionOf(-0.001))
        assertNull(TrendDirectionRule.directionOf(0.0))
        assertNull(TrendDirectionRule.directionOf(null))
    }

    @Test
    fun `negative floor is rejected`() {
        assertThrows<IllegalArgumentException> {
            TrendDirectionRule.evaluate(emptyList(), emptyList(), asOf, TrendVariant.FOUR_HOUR, minAbsSlopePct = -0.1)
        }
    }

    @Test
    fun `evaluation invariant — exactly one of direction and reason`() {
        assertThrows<IllegalArgumentException> {
            TrendDirectionRule.Evaluation(direction = null, reason = null, slope4hPct = null, slope1dPct = null)
        }
        assertThrows<IllegalArgumentException> {
            TrendDirectionRule.Evaluation(
                direction = SignalDirection.LONG,
                reason = TrendDirectionRule.NoDirectionReason.EXACT_FLAT,
                slope4hPct = 1.0,
                slope1dPct = null,
            )
        }
    }
}
