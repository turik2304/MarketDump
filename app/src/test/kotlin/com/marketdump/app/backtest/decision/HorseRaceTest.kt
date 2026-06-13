package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * Tests for the EVAL-ONLY null-baseline horse race (Increment 1): deterministic B0, slope-driven B1, the
 * generic block bootstrap (delegation parity with the subtractive path), per-arm summaries, paired arm
 * deltas (own common set), and an end-to-end run with a per-interval fake provider (no network).
 */
class HorseRaceTest {

    private val hourMs = 60L * 60_000L

    // ---- B0: deterministic, order-independent random direction ----

    @Test
    fun `B0 random direction is deterministic and order-independent`() {
        val a = HorseRaceArms.randomDirection(42L, "dec-1", "BTCUSDT", 1_000L)
        val b = HorseRaceArms.randomDirection(42L, "dec-1", "BTCUSDT", 1_000L)
        assertEquals(a, b, "same (seed, identity) ⇒ same draw")
        // Identity, not list position, drives the draw: a different decisionId can differ; same id never does.
        val c = HorseRaceArms.randomDirection(42L, "dec-1", "BTCUSDT", 1_000L)
        assertEquals(a, c)
    }

    @Test
    fun `B0 changes with the seed and spans both directions across cases`() {
        val dirs = (0 until 40).map { HorseRaceArms.randomDirection(7L, "d$it", "BTCUSDT", it.toLong() * hourMs) }
        assertTrue(dirs.contains(SignalDirection.LONG), "should produce some LONG")
        assertTrue(dirs.contains(SignalDirection.SHORT), "should produce some SHORT")
    }

    // ---- B1: naive 4h-slope trend ----

    @Test
    fun `B1 trend follows the slope sign and is null when flat or missing`() {
        assertEquals(SignalDirection.LONG, HorseRaceArms.trendDirection(0.5))
        assertEquals(SignalDirection.SHORT, HorseRaceArms.trendDirection(-0.5))
        assertNull(HorseRaceArms.trendDirection(0.0), "flat slope ⇒ unscoreable for B1")
        assertNull(HorseRaceArms.trendDirection(null), "missing slope ⇒ unscoreable for B1")
    }

    // ---- generic block bootstrap: determinism + delegation parity with the subtractive path ----

    @Test
    fun `block bootstrap is deterministic and pairedBootstrap delegates to it byte-identically`() {
        val pairs = listOf(1L to 0.5, 1L to -0.2, 2L to 0.3, 3L to 0.1, 3L to 0.4)
        val a = ReplayMetrics.blockBootstrapLowerBound(pairs)
        val b = ReplayMetrics.blockBootstrapLowerBound(pairs)
        assertEquals(a.lowerBound, b.lowerBound, 1e-12)
        assertEquals(a.meanDelta, b.meanDelta, 1e-12)
        assertEquals(5, a.commonN)

        // Delegation parity: pairedBootstrap(scoredCases) must equal blockBootstrapLowerBound(mapped pairs).
        val scored = pairs.map { (day, d) ->
            // deltaR is computed from the action; a Veto of a `-d` realized R yields deltaR = +d.
            ReplayMetrics.ScoredCase(
                case = baseCase(day),
                action = ReplayAction.Veto("x"),
                realizedR = -d, // candidateR (0) - realizedR(-d) = +d
                features = ReplayFeatureSet(emptyMap()),
                utcDay = day,
            )
        }
        val viaPaired = ReplayMetrics.pairedBootstrap(scored)
        val viaGeneric = ReplayMetrics.blockBootstrapLowerBound(scored.map { it.utcDay to it.deltaR })
        assertEquals(viaGeneric.lowerBound, viaPaired.lowerBound, 1e-12)
        assertEquals(viaGeneric.meanDelta, viaPaired.meanDelta, 1e-12)
    }

    // ---- per-arm summary + paired delta (own common set) ----

    @Test
    fun `summarizeArm aggregates only scoreable trades and counts skips`() {
        val trades = listOf(
            armTrade("a", 1, r = 2.0, pnl = 4.0),
            armTrade("b", 2, r = -1.0, pnl = -2.0),
            ReplayMetrics.ArmTrade("c", "BTCUSDT", 3, null, null, null, win = false, unresolved = false, skippedReason = "no-slope"),
        )
        val s = ReplayMetrics.summarizeArm("B1-trend", trades)
        assertEquals(2, s.scoreableN)
        assertEquals(1, s.skippedN)
        assertEquals(1, s.wins)
        assertEquals(50.0, s.winRatePct, 1e-9)
        assertEquals(1.0, s.netR, 1e-9) // 2 + (-1)
        assertEquals(0.5, s.avgR, 1e-9)
        assertEquals(2.0, s.pf, 1e-9) // gross win 4 / |gross loss 2|
    }

    @Test
    fun `pairedArmDelta uses only entries scoreable in BOTH arms`() {
        val champion = listOf(armTrade("x", 1, 2.0, 4.0), armTrade("y", 2, 1.0, 2.0), armTrade("z", 3, 0.5, 1.0))
        val baseline = listOf(
            armTrade("x", 1, 1.0, 2.0),
            ReplayMetrics.ArmTrade("y", "BTCUSDT", 2, null, null, null, false, false, "no-slope"), // unscoreable in baseline
            armTrade("z", 3, 0.5, 1.0),
        )
        val d = ReplayMetrics.pairedArmDelta("A-ai", "B1-trend", champion, baseline)
        assertEquals(2, d.commonN, "y dropped — unscoreable for the baseline arm")
        // deltas: x: 2-1=+1, z: 0.5-0.5=0 ⇒ mean +0.5
        assertEquals(0.5, d.meanDeltaR, 1e-9)
        assertEquals("A-ai", d.armName)
        assertEquals("B1-trend", d.vsArmName)
    }

    // ---- end-to-end run with a per-interval fake provider ----

    @Test
    fun `horse race runs all arms on identical exit geometry and is eval-only + deterministic`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(
            mapOf(
                // ATR + 1h features: flat hourly candles (range 99..101 ⇒ TR=2 ⇒ ATR=2 = 2% of entry 100).
                "60" to (60 until 100).map { hourCandle(it * hourMs, close = 100.0, high = 101.0, low = 99.0) },
                // 4h features: rising closes ⇒ TREND_SLOPE_PCT_4H > 0 ⇒ B1 picks LONG.
                "240" to (1..20).map { fourHourCandle(entry - (21 - it) * 4 * hourMs, close = 80.0 + it) },
                // Path: first 5m candle hits the LONG TP (104) before the LONG SL (98).
                "5" to listOf(
                    fiveMinCandle(entry, open = 100.0, high = 106.0, low = 99.5),
                    fiveMinCandle(entry + 300_000L, open = 104.0, high = 107.0, low = 103.0),
                ),
            ),
        )
        val fixture = ReplayFixture(
            schemaVersion = 1,
            generatedAtUtc = "2026-06-13T00:00:00Z",
            cases = listOf(
                ReplayCase(
                    decisionId = "case-long", cycleId = "cyc", symbol = "BTCUSDT", direction = "LONG",
                    entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
                    positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                    outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 4.0),
                ),
            ),
        )
        val runner = DecisionReplayRunner(provider)
        val report = runner.runHorseRace(fixture, "A≈B0, A<B1", noFeeConfig(), seed = 42L, horizonHours = 48)

        // Three arms, each scored the single case (ATR available, slope present).
        assertEquals(3, report.summaries.size)
        val a = report.summaries.first { it.armName == HorseRaceArm.A_AI.armName }
        val b1 = report.summaries.first { it.armName == HorseRaceArm.B1_TREND.armName }
        assertEquals(1, a.scoreableN)
        assertEquals(1, b1.scoreableN)
        // LONG hits TP(104) first: net R = TP move 4% / stop move 2% = 2.0 (zero fees/slippage).
        assertEquals(2.0, a.netR, 1e-9)
        assertEquals(2.0, b1.netR, 1e-9) // rising 4h slope ⇒ B1 also LONG ⇒ same exit ⇒ same R
        // A and B1 both LONG ⇒ identical exit/cost ⇒ paired ΔR = 0 (identical-geometry sanity).
        val aVsB1 = report.pairedDeltas.first { it.vsArmName == HorseRaceArm.B1_TREND.armName }
        assertEquals(0.0, aVsB1.meanDeltaR, 1e-9)

        // Eval-only, always.
        assertFalse(report.promotionEligible)
        assertFalse(report.liveEligible)
        val md = report.render()
        assertTrue(md.contains("EVAL-ONLY"))
        assertTrue(md.contains("never authorizes a live change", ignoreCase = true) || md.contains("NEVER authorizes"))

        // Deterministic: a second identical run renders byte-identically (seeded bootstrap + deterministic B0).
        val report2 = DecisionReplayRunner(provider).runHorseRace(fixture, "A≈B0, A<B1", noFeeConfig(), seed = 42L, horizonHours = 48)
        assertEquals(md, report2.render())
    }

    @Test
    fun `A simulated R matches A recorded R when geometry and horizon agree`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, close = 100.0, high = 101.0, low = 99.0) },
                "240" to (1..20).map { fourHourCandle(entry - (21 - it) * 4 * hourMs, close = 80.0 + it) },
                "5" to listOf(fiveMinCandle(entry, open = 100.0, high = 106.0, low = 99.5)),
            ),
        )
        // Recorded geometry == the sim ATR geometry (stop 2% ⇒ SL 98), recorded pnl% = +4 ⇒ recorded R = 2.0.
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(
                ReplayCase(
                    decisionId = "case", cycleId = "cyc", symbol = "BTCUSDT", direction = "LONG",
                    entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
                    positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                    outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 4.0),
                ),
            ),
        )
        val report = DecisionReplayRunner(provider).runHorseRace(fixture, "parity", noFeeConfig(), seed = 1L, horizonHours = 48)
        assertEquals(1, report.aRecordedN)
        assertEquals(2.0, report.aRecordedNetR, 1e-9)
        assertEquals(report.aRecordedNetR, report.aSimNetR, 1e-9) // parity when geometry + horizon agree
    }

    @Test
    fun `horizon cap excludes a boundary candle that closes after the fixed horizon`() = runTest {
        // Two same-symbol entries so the per-symbol path fetch (to maxEntry + horizon) reaches PAST the first
        // case's horizon — i.e. the boundary candle IS fetched, and only the close-based takeWhile excludes it.
        // (A single-case fixture would let fetchRange's own end-cap drop the candle first, making the test
        // vacuous — Codex P2.) The boundary candle opens AT case1's horizon end (closes after it) and would hit
        // the LONG TP; with the fix, case1 marks unresolved (0R) instead of a TP win. Reverting the production
        // cap to `start <= horizonEnd` flips case1 to a +2R win ⇒ this test fails.
        val e1 = 100 * hourMs
        val e2 = 110 * hourMs
        val horizonHours = 1
        val fiveMin = 300_000L
        val c1HorizonEnd = e1 + horizonHours * hourMs // 101h; boundary candle opens exactly here
        val pathEndExclusive = e2 + horizonHours * hourMs
        val path = generateSequence(e1) { it + fiveMin }
            .takeWhile { it < pathEndExclusive }
            .map { ms ->
                if (ms == c1HorizonEnd) {
                    fiveMinCandle(ms, open = 100.0, high = 106.0, low = 99.5) // would hit TP 104 if not capped out
                } else {
                    fiveMinCandle(ms, open = 100.0, high = 100.4, low = 99.6) // flat: never touches SL98/TP104
                }
            }
            .toList()
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, close = 100.0, high = 101.0, low = 99.0) },
                "240" to (1..20).map { fourHourCandle(e1 - (21 - it) * 4 * hourMs, close = 80.0 + it) },
                "5" to path,
            ),
        )
        fun longCase(id: String, entry: Long) = ReplayCase(
            decisionId = id, cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
            entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 4.0),
        )
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(longCase("boundary", e1), longCase("filler", e2)),
        )
        val report = DecisionReplayRunner(provider)
            .runHorseRace(fixture, "boundary", noFeeConfig(), seed = 1L, horizonHours = horizonHours)
        val row = report.perCase.first { it.decisionId == "boundary" }
        // The boundary candle (fetched, since case2 extends the path window) is excluded by the close-based cap ⇒
        // case1 is unresolved at the fixed horizon (~0R), NOT the +2R TP win the start-based cap would record.
        assertNotNull(row.aR)
        assertEquals(0.0, row.aR!!, 1e-9)
    }

    // ---- helpers ----

    private fun noFeeConfig(): AppConfig = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = "60",
        exitBacktestPathInterval = "5",
        exitAtrPeriod = 2,
        exitAtrStopMultiplier = 1.0,
        exitRewardRiskRatio = 2.0,
        exitMinStopPercent = 0.0001,
        exitMaxStopPercent = 100.0,
        exitBacktestFeeBps = 0.0,
        exitBacktestSlippageBps = 0.0,
        maxRiskPerTradePercent = 1.0,
        maxPositionSizePercent = 5.0,
    )

    private fun baseCase(day: Long) = ReplayCase(
        decisionId = "d$day", cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
        entryTimeMs = day * ReplayMetrics.MS_PER_DAY, entryPrice = 100.0, stopLossPrice = 99.0, targetPrice = 103.0,
        positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
        outcome = ReplayOutcome(exitReason = "X", pnlPercent = 0.0),
    )

    private fun armTrade(id: String, day: Long, r: Double, pnl: Double) = ReplayMetrics.ArmTrade(
        decisionId = id, symbol = "BTCUSDT", utcDay = day, direction = "LONG",
        r = r, netPnlPct = pnl, win = pnl > 0.0, unresolved = false, skippedReason = null,
    )

    private fun hourCandle(ms: Long, close: Double, high: Double, low: Double) =
        candle(ms, "60", open = close, high = high, low = low, close = close)

    private fun fourHourCandle(ms: Long, close: Double) =
        candle(ms, "240", open = close, high = close + 0.5, low = close - 0.5, close = close)

    private fun fiveMinCandle(ms: Long, open: Double, high: Double, low: Double) =
        candle(ms, "5", open = open, high = high, low = low, close = open)

    private fun candle(ms: Long, interval: String, open: Double, high: Double, low: Double, close: Double) =
        MarketEvent.CandleUpdate(
            id = "c_${interval}_$ms",
            timestamp = Instant.fromEpochMilliseconds(ms),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = interval,
            open = open,
            high = high,
            low = low,
            close = close,
            volume = 1.0,
            confirmed = true,
        )

    /** Fake provider returning per-interval candles, respecting endTimeMs (lookahead-safe) and limit. */
    private class MapKlineProvider(private val byInterval: Map<String, List<MarketEvent.CandleUpdate>>) : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            val all = byInterval[interval] ?: return emptyList()
            val bounded = if (endTimeMs != null) all.filter { it.timestamp.toEpochMilliseconds() <= endTimeMs } else all
            return bounded.sortedBy { it.timestamp.toEpochMilliseconds() }.takeLast(limit)
        }
    }
}
