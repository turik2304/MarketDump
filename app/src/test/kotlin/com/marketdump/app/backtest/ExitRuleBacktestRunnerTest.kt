package com.marketdump.app.backtest

import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradingSignal
import com.marketdump.strategy.AtrEstimator
import com.marketdump.strategy.AtrExitPlanner
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class ExitRuleBacktestRunnerTest {

    private val hourMs = 60L * 60_000L

    /** No clamping (min≈0/max=100), stride=1 (cadence==atr interval), short ATR period — deterministic. */
    private fun cfg(
        period: Int = 2,
        stopMult: Double = 1.0,
        rr: Double = 2.0,
        lookbackDays: Int = 21,
    ) = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = "60",
        exitBacktestPathInterval = "5",
        exitAtrPeriod = period,
        exitAtrStopMultiplier = stopMult,
        exitRewardRiskRatio = rr,
        exitMinStopPercent = 0.0001,
        exitMaxStopPercent = 100.0,
        exitBacktestFeeBps = 5.5,
        exitBacktestSlippageBps = 2.0,
        exitBacktestLookbackDays = lookbackDays,
        analysisCycleIntervalMinutes = 60, // stride = cadence/atrInterval = 1
        maxRiskPerTradePercent = 1.0,
        maxPositionSizePercent = 5.0,
    )

    private fun candle(startMs: Long, high: Double, low: Double, close: Double = 100.0, interval: String = "60", confirmed: Boolean = true) =
        MarketEvent.CandleUpdate(
            id = "c_${interval}_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = interval,
            open = close,
            high = high,
            low = low,
            close = close,
            volume = 1.0,
            confirmed = confirmed,
        )

    /** [n] flat 1h candles (range 99..101, close 100) ⇒ TR=2 each ⇒ ATR=2 = 2% of entry 100. */
    private fun flatHourCandles(n: Int) = (0 until n).map { candle(it * hourMs, high = 101.0, low = 99.0) }

    private fun runner(config: AppConfig, provider: KlineProvider) = ExitRuleBacktestRunner(config, provider)

    // ---- Lookahead-freeness (the mandatory test) ----

    @Test
    fun `a post-entry volatility spike does not change an earlier entry's ATR exit`() {
        val r = runner(cfg(period = 2), EmptyProvider)
        val calm = flatHourCandles(6)
        // Same series, but candle index 4 becomes a huge-range spike (close still 100 ⇒ entry price unchanged).
        val spiked = calm.toMutableList().apply {
            this[4] = candle(4 * hourMs, high = 200.0, low = 50.0)
        }
        val path = listOf(candle(100 * hourMs, high = 101.0, low = 99.0, interval = "5"))

        val calmEvals = r.evaluate("BTCUSDT", calm, path).evals
        val spikedEvals = r.evaluate("BTCUSDT", spiked, path).evals

        // Entry indices start at period(2), step 1 ⇒ [2,3,4,5]; each yields LONG then SHORT.
        // Entry i=3 LONG sits at position (3-2)*2 = 2; its ATR uses candles [0..3], BEFORE the index-4 spike.
        val entry3LongCalm = calmEvals[2]
        val entry3LongSpiked = spikedEvals[2]
        assertEquals(SignalDirection.LONG, entry3LongCalm.direction)
        assertEquals(98.0, entry3LongCalm.atr.stopLossPrice, 1e-9)   // ATR 2% ⇒ SL 100-2
        assertEquals(
            entry3LongCalm.atr.stopLossPrice,
            entry3LongSpiked.atr.stopLossPrice,
            1e-9,
            "spike at index 4 (after entry 3) must NOT alter entry 3's ATR stop",
        )

        // Sanity (non-vacuous): entry i=5 LONG (position (5-2)*2 = 6) DOES include the spike in its ATR window,
        // so the two series MUST diverge there.
        assertNotEquals(
            calmEvals[6].atr.stopLossPrice,
            spikedEvals[6].atr.stopLossPrice,
            "spike at index 4 SHOULD change entry 5's ATR stop — otherwise the fixture proves nothing",
        )
    }

    // ---- Path simulation outcomes ----

    @Test
    fun `LONG path reaching TP first is a win and one reaching SL first is a loss`() {
        val r = runner(cfg(), EmptyProvider)
        val atrCandles = flatHourCandles(3) // single entry at index 2, entry price 100
        val entryCloseMs = 2 * hourMs + hourMs

        val tpPath = listOf(candle(entryCloseMs, high = 106.0, low = 99.5, interval = "5")) // hits ATR TP 104, not SL 98
        val slPath = listOf(candle(entryCloseMs, high = 100.5, low = 95.0, interval = "5")) // hits ATR SL 98, not TP 104

        val tpLong = r.evaluate("BTCUSDT", atrCandles, tpPath).evals.first { it.direction == SignalDirection.LONG }
        val slLong = r.evaluate("BTCUSDT", atrCandles, slPath).evals.first { it.direction == SignalDirection.LONG }

        assertTrue(tpLong.atrTouch is ExitRuleBacktestRunner.Touch.Tp, "expected TP touch, got ${tpLong.atrTouch}")
        assertTrue(slLong.atrTouch is ExitRuleBacktestRunner.Touch.Sl, "expected SL touch, got ${slLong.atrTouch}")
    }

    @Test
    fun `a candle straddling both triggers is ambiguous and resolves by tie-break policy`() = runTest {
        // One entry; a single huge-range path candle straddles every TP and SL (both arms, both directions).
        val provider = FakeKlineProvider(
            byInterval = mapOf(
                "60" to flatHourCandles(3),
                "5" to listOf(candle(3 * hourMs, high = 10_000.0, low = 1.0, interval = "5")),
            ),
        )
        val report = runner(cfg(), provider).run(listOf("BTCUSDT"), nowMs = 100 * hourMs)

        assertEquals(2, report.tradesEvaluated) // 1 grid entry × {LONG, SHORT}
        assertEquals(0, report.skippedNoAtr)

        val atrPessimistic = report.stat(ExitRuleBacktestRunner.Arm.ATR, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        val atrOptimistic = report.stat(ExitRuleBacktestRunner.Arm.ATR, ExitRuleBacktestRunner.TieBreak.TP_FIRST)
        assertEquals(2, atrPessimistic.losses, "SL-first must treat both-touch as losses")
        assertEquals(0, atrPessimistic.wins)
        assertEquals(2, atrOptimistic.wins, "TP-first must treat both-touch as wins")
        assertEquals(0, atrOptimistic.losses)

        // Fixed arm sees the same straddle (its wider stops are also engulfed).
        assertEquals(2, report.stat(ExitRuleBacktestRunner.Arm.FIXED, ExitRuleBacktestRunner.TieBreak.SL_FIRST).losses)
        assertEquals(2, report.stat(ExitRuleBacktestRunner.Arm.FIXED, ExitRuleBacktestRunner.TieBreak.TP_FIRST).wins)
    }

    @Test
    fun `a path that never reaches either trigger is unresolved`() = runTest {
        val provider = FakeKlineProvider(
            byInterval = mapOf(
                "60" to flatHourCandles(3),
                // Stays inside both arms' triggers (ATR SL 98 / TP 104; fixed SL 80 / TP 103).
                "5" to listOf(candle(3 * hourMs, high = 101.0, low = 99.0, interval = "5")),
            ),
        )
        val report = runner(cfg(), provider).run(listOf("BTCUSDT"), nowMs = 100 * hourMs)
        val atr = report.stat(ExitRuleBacktestRunner.Arm.ATR, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        // `unresolved` stays a diagnostic, but each unresolved trade is now MARKED to the window-end price
        // (this flat candle's close == entry 100), so it realizes a tiny fee/slippage loss and feeds wins/losses.
        assertEquals(2, atr.unresolved, "diagnostic: neither trigger was hit")
        assertEquals(2, atr.wins + atr.losses, "marked-to-window-end trades still realize a PnL")
        assertEquals(2, atr.losses, "flat mark (== entry) nets slightly negative after fees ⇒ loss")
        assertEquals(0, atr.wins)
    }

    @Test
    fun `unresolved trades are marked to the window-end price and bucket by realized sign`() = runTest {
        // Two 5m path candles; neither hits any trigger (ATR LONG 98/104, SHORT 102/96), then price closes at
        // 101. Entry = first path candle's open (100); window-end mark = last candle's close (101). The upward
        // drift makes LONG a marked win and SHORT a marked loss — both still counted in `unresolved`.
        val entryCloseMs = 3 * hourMs // grid entry at atr index 2 (period 2) ⇒ decision at that candle's close
        val provider = FakeKlineProvider(
            byInterval = mapOf(
                "60" to flatHourCandles(3),
                "5" to listOf(
                    candle(entryCloseMs, high = 101.0, low = 99.0, close = 100.0, interval = "5"),
                    candle(entryCloseMs + 5 * 60_000L, high = 101.5, low = 100.5, close = 101.0, interval = "5"),
                ),
            ),
        )
        val atr = runner(cfg(), provider).run(listOf("BTCUSDT"), nowMs = 100 * hourMs)
            .stat(ExitRuleBacktestRunner.Arm.ATR, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        assertEquals(2, atr.unresolved, "diagnostic: neither trade hit a trigger")
        assertEquals(1, atr.wins, "LONG marked at 101 > entry 100 ⇒ win")
        assertEquals(1, atr.losses, "SHORT marked at 101 > entry 100 ⇒ loss")
        assertTrue(atr.avgWinPct > 0.0 && atr.avgLossPct < 0.0, "marked PnL has the correct sign per direction")
    }

    // ---- Fixed geometry + cost model ----

    @Test
    fun `fixed plan is the production 20 percent SL and 3 percent TP geometry`() {
        val r = runner(cfg(), EmptyProvider)
        val long = r.fixedPlanFor(SignalDirection.LONG, 100.0)
        assertEquals(80.0, long.stopLossPrice, 1e-9)  // 1.0/5.0 = 20% stop
        assertEquals(103.0, long.targetPrice, 1e-9)
        val short = r.fixedPlanFor(SignalDirection.SHORT, 100.0)
        assertEquals(120.0, short.stopLossPrice, 1e-9)
        assertEquals(97.0, short.targetPrice, 1e-9)
    }

    @Test
    fun `net pnl applies fees and slippage and respects direction`() {
        val r = runner(cfg(), EmptyProvider)
        // LONG winner: gross +10% minus ~0.11% fees and ~0.04% round-trip slippage ⇒ positive but below 10%.
        val longWin = r.netPnlPercent(SignalDirection.LONG, entryPrice = 100.0, exitPrice = 110.0)
        assertTrue(longWin in 9.5..9.95, "expected ~9.85%, got $longWin")
        // LONG exiting below entry is a loss.
        assertTrue(r.netPnlPercent(SignalDirection.LONG, 100.0, 90.0) < 0.0)
        // SHORT profits when price falls.
        val shortWin = r.netPnlPercent(SignalDirection.SHORT, entryPrice = 100.0, exitPrice = 90.0)
        assertTrue(shortWin in 9.5..9.95, "expected ~9.85%, got $shortWin")
        assertTrue(r.netPnlPercent(SignalDirection.SHORT, 100.0, 110.0) < 0.0)
    }

    // ---- ENABLE verdict floor ----

    private fun armStats(avgR: Double, profitFactor: Double) = ExitRuleBacktestRunner.ArmStats(
        arm = ExitRuleBacktestRunner.Arm.ATR,
        tieBreak = ExitRuleBacktestRunner.TieBreak.SL_FIRST,
        trades = 10, wins = 5, losses = 5, unresolved = 0,
        winRatePct = 50.0, avgWinPct = 1.0, avgLossPct = -1.0,
        profitFactor = profitFactor, expectancyPct = 0.0, avgRMultiple = avgR,
        unresolvedRatePct = 0.0, avgMaePct = 0.0,
    )

    @Test
    fun `enable verdict requires an absolute floor, not merely beating fixed`() {
        // +EV, clears the PF floor, and beats fixed → eligible.
        assertTrue(ExitRuleBacktestRunner.BacktestReport.isEnableEligible(armStats(0.30, 1.4), armStats(-0.10, 0.8)))
        // "Beats" a worse fixed but is itself negative-EV → NOT eligible.
        assertFalse(ExitRuleBacktestRunner.BacktestReport.isEnableEligible(armStats(-0.05, 0.9), armStats(-0.20, 0.7)))
        // +EV and beats fixed but PF below the 1.2 floor → NOT eligible.
        assertFalse(ExitRuleBacktestRunner.BacktestReport.isEnableEligible(armStats(0.05, 1.1), armStats(0.01, 1.05)))
    }

    @Test
    fun `fixed arm with infinite profit factor no longer blocks an eligible ATR arm`() {
        // Regression for C.P0′: the old gate required atr.PF > fixed.PF; with fixed PF = +Infinity (its wide
        // stop is rarely first-touch even after window-end marking) that was unsatisfiable. The relative bar
        // is now risk-normalized avg-R only.
        val atr = armStats(avgR = 0.30, profitFactor = 1.5)
        assertTrue(
            ExitRuleBacktestRunner.BacktestReport.isEnableEligible(atr, armStats(avgR = 0.10, profitFactor = Double.POSITIVE_INFINITY)),
            "fixed +Infinity PF must NOT block an ATR arm that clears the floor and beats fixed avg-R",
        )
        // ATR must still BEAT fixed on avg-R: a higher fixed avg-R blocks even with the floor cleared.
        assertFalse(
            ExitRuleBacktestRunner.BacktestReport.isEnableEligible(atr, armStats(avgR = 0.40, profitFactor = Double.POSITIVE_INFINITY)),
            "ATR must still beat fixed on avg-R",
        )
    }

    // ---- Robustness ----

    @Test
    fun `a symbol whose fetch fails is reported as degraded, not fatal`() = runTest {
        val provider = FakeKlineProvider(
            byInterval = mapOf(
                "60" to flatHourCandles(3),
                "5" to listOf(candle(3 * hourMs, high = 106.0, low = 99.5, interval = "5")),
            ),
            throwForSymbol = "ETHUSDT",
        )
        val report = runner(cfg(), provider).run(listOf("BTCUSDT", "ETHUSDT"), nowMs = 100 * hourMs)
        assertEquals(listOf("ETHUSDT"), report.degraded)
        assertTrue(report.perSymbolTrades.containsKey("BTCUSDT"))
        assertTrue(report.render().contains("DEGRADED"))
    }

    @Test
    fun `fetchRange drops still-forming (unconfirmed) candles`() = runTest {
        // The exchange-time confirmation can still hand back a forming candle if the host-clock end-cap is
        // skewed; fetchRange must exclude any candle the provider flagged unconfirmed.
        val minute = 60_000L
        val closed = (0..4).map { candle(it * minute, high = 101.0, low = 99.0, interval = "1") }
        val forming = candle(5 * minute, high = 101.0, low = 99.0, interval = "1", confirmed = false)
        val provider = FakeKlineProvider(byInterval = mapOf("1" to (closed + forming)))

        val fetched = runner(cfg(), provider).fetchRange("BTCUSDT", "1", startMs = 0L, endMs = 6 * minute)

        assertEquals(5, fetched.size, "the still-forming candle must be excluded")
        assertTrue(fetched.none { it.timestamp.toEpochMilliseconds() == 5 * minute }, "forming candle leaked into the window")
    }

    @Test
    fun `pagination walks the window backwards across pages and de-duplicates`() = runTest {
        // 1500 one-minute candles (> the 1000 page cap) ⇒ at least two pages must be stitched.
        val total = 1_500
        val minute = 60_000L
        val candles = (0 until total).map { candle(it * minute, high = 101.0, low = 99.0, interval = "1") }
        val provider = FakeKlineProvider(byInterval = mapOf("1" to candles))

        val fetched = runner(cfg(), provider).fetchRange("BTCUSDT", "1", startMs = 0L, endMs = total * minute)
        assertEquals(total, fetched.size, "every candle in the window should be reconstructed exactly once")
        assertEquals(0L, fetched.first().timestamp.toEpochMilliseconds())
        assertEquals((total - 1) * minute, fetched.last().timestamp.toEpochMilliseconds())
    }

    // ---- Entry sourcing: repository-first, grid fallback ----

    private fun analysis(tsMs: Long, direction: SignalDirection, symbol: String = "BTCUSDT") = AnalysisResult(
        analysisId = "a$tsMs",
        provider = "test",
        modelId = "m",
        timestamp = Instant.fromEpochMilliseconds(tsMs),
        marketSentiment = Sentiment.NEUTRAL,
        confidenceScore = 0.7,
        keyInsights = emptyList(),
        signals = listOf(TradingSignal(symbol, direction, 0.7, "rationale", TimeHorizon.SHORT)),
        reasoning = "r",
        riskFactors = emptyList(),
        timeHorizon = TimeHorizon.SHORT,
    )

    @Test
    fun `signal-conditioned entries are used when the repository has enough history`() = runTest {
        val atr = flatHourCandles(30)
        val path = listOf(candle(30 * hourMs, high = 101.0, low = 99.0, interval = "5"))
        val provider = FakeKlineProvider(mapOf("60" to atr, "5" to path))
        // 25 directional results (>= the 20 minimum) at candle indices 5..29.
        val results = (5..29).map { analysis(it * hourMs, SignalDirection.LONG) }
        val report = ExitRuleBacktestRunner(cfg(), provider, FakeAnalysisResultRepository(results))
            .run(listOf("BTCUSDT"), nowMs = 200 * hourMs)

        assertTrue(report.signalConditioned, "expected signal-conditioned entries, got: ${report.entrySource}")
        assertTrue(report.entrySource.contains("signal-conditioned"), report.entrySource)
        assertEquals(25, report.tradesEvaluated, "one trade per signal entry (single direction)")
    }

    @Test
    fun `falls back to the grid when the repository has too few entries`() = runTest {
        val atr = flatHourCandles(30)
        val path = listOf(candle(30 * hourMs, high = 101.0, low = 99.0, interval = "5"))
        val provider = FakeKlineProvider(mapOf("60" to atr, "5" to path))
        val results = (5..9).map { analysis(it * hourMs, SignalDirection.LONG) } // 5 < 20
        val report = ExitRuleBacktestRunner(cfg(), provider, FakeAnalysisResultRepository(results))
            .run(listOf("BTCUSDT"), nowMs = 200 * hourMs)

        assertFalse(report.signalConditioned)
        assertTrue(report.entrySource.contains("grid"), report.entrySource)
        // Grid: indices 2..29 (28) × {LONG, SHORT} = 56.
        assertEquals(56, report.tradesEvaluated)
    }

    @Test
    fun `entry source is decided per symbol so a thin-history symbol still gets grid coverage`() = runTest {
        val atr = flatHourCandles(30)
        val path = listOf(candle(30 * hourMs, high = 101.0, low = 99.0, interval = "5"))
        val provider = FakeKlineProvider(mapOf("60" to atr, "5" to path))
        // 25 BTC signals (>= 20), ZERO ETH signals.
        val results = (5..29).map { analysis(it * hourMs, SignalDirection.LONG, symbol = "BTCUSDT") }
        val report = ExitRuleBacktestRunner(cfg(), provider, FakeAnalysisResultRepository(results))
            .run(listOf("BTCUSDT", "ETHUSDT"), nowMs = 200 * hourMs)

        assertEquals(25, report.perSymbolTrades["BTCUSDT"], "BTC has enough signals → signal-conditioned")
        assertEquals(56, report.perSymbolTrades["ETHUSDT"], "ETH has none → grid fallback, not skipped")
        assertFalse(report.signalConditioned, "mixed sources are not globally signal-conditioned")
        assertTrue(report.entrySource.contains("signal-conditioned") && report.entrySource.contains("grid"), report.entrySource)
    }

    @Test
    fun `signal-entry fill and path start at the signal time, not the prior candle close`() {
        val r = runner(cfg(period = 2), EmptyProvider)
        val half = 30 * 60_000L
        val atr = flatHourCandles(5) // 1h candles at indices 0..4
        val signalTime = 3 * hourMs + half // 3h30m ⇒ last fully-closed ATR candle is index 2 (closes at 3h)

        // A PRE-signal 5m spike that would instantly resolve the trade if (wrongly) counted, then flat after.
        val preSignalSpike = candle(3 * hourMs, high = 10_000.0, low = 1.0, interval = "5")
        val postSignalFlat = (0..5).map { candle(signalTime + it * 5 * 60_000L, high = 101.0, low = 99.0, interval = "5") }
        val path = listOf(preSignalSpike) + postSignalFlat

        val entries = r.signalEntries("BTCUSDT", listOf(analysis(signalTime, SignalDirection.LONG)), atr)
        assertEquals(1, entries.size)
        assertEquals(2, entries[0].atrIndex, "ATR must use candles closed by the signal time")
        assertEquals(signalTime, entries[0].entryTimeMs)

        val eval = r.evaluateEntries("BTCUSDT", entries, atr, path).evals.single()
        assertEquals(100.0, eval.entryPrice, 1e-9) // open of the first path candle at/after the signal
        assertTrue(
            eval.atrTouch is ExitRuleBacktestRunner.Touch.Unresolved,
            "the pre-signal spike must be excluded; flat post-signal path leaves it unresolved, got ${eval.atrTouch}",
        )
    }

    // ---- ADR-006 sweep surface: candidate-aware overloads + perTrade (additive, eval-only) ----

    @Test
    fun `gridEntries(cellConfig) generates per-cell entries, not the runner's own config`() {
        val r = runner(cfg(period = 2), EmptyProvider) // runner's own period = 2
        val atr = flatHourCandles(40)
        val noArg = r.gridEntries(atr)
        val cellA = r.gridEntries(atr, cfg().copy(exitAtrInterval = "5", exitAtrPeriod = 10))
        val cellB = r.gridEntries(atr, cfg().copy(exitAtrInterval = "60", exitAtrPeriod = 14))

        assertEquals(2, noArg.first().atrIndex, "no-arg uses the runner's own period (2)")
        assertEquals(10, cellA.first().atrIndex, "cell A starts at its own period (10)")
        assertEquals(14, cellB.first().atrIndex, "cell B starts at its own period (14)")
        assertNotEquals(cellA, cellB, "different (interval,period) cells must yield different entry sets")
    }

    @Test
    fun `atrPlanFor candidate overload uses the supplied config + planner, not the runner's`() {
        val r = runner(cfg(period = 2, stopMult = 1.0), EmptyProvider)
        val pre = flatHourCandles(4) // TR=2 ⇒ ATR 2% at entry 100
        val candCfg = cfg(period = 2, stopMult = 2.0) // candidate doubles the stop multiplier
        val plan = r.atrPlanFor(SignalDirection.LONG, 100.0, pre, candCfg, AtrExitPlanner(candCfg))!!
        assertEquals(96.0, plan.stopLossPrice, 1e-9) // 100 - (2% × 2.0) = 100 - 4
    }

    @Test
    fun `atrPlanFor candidate overload honors the Wilder-RMA estimator`() {
        val r = runner(cfg(period = 3), EmptyProvider)
        val pre = listOf(
            candle(0, high = 101.0, low = 99.0),          // base
            candle(hourMs, high = 140.0, low = 60.0),     // TR 80 spike
            candle(2 * hourMs, high = 101.0, low = 99.0), // TR 2
            candle(3 * hourMs, high = 101.0, low = 99.0), // TR 2
            candle(4 * hourMs, high = 101.0, low = 99.0), // TR 2
        )
        val cc = cfg(period = 3, stopMult = 1.0)
        val sma = r.atrPlanFor(SignalDirection.LONG, 100.0, pre, cc, AtrExitPlanner(cc, AtrEstimator.SMA))!!
        val rma = r.atrPlanFor(SignalDirection.LONG, 100.0, pre, cc, AtrExitPlanner(cc, AtrEstimator.WILDER_RMA))!!
        assertNotEquals(sma.stopLossPrice, rma.stopLossPrice, "RMA retains the early spike ⇒ different ATR")
        assertTrue(rma.stopLossPrice < sma.stopLossPrice, "RMA ATR > SMA ATR here ⇒ lower LONG stop")
    }

    @Test
    fun `perTrade resolves exit, buckets by realized sign, and is null-R when stop equals entry`() {
        val r = runner(cfg(), EmptyProvider)
        val plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 98.0, targetPrice = 104.0)
        val sl = ExitRuleBacktestRunner.TieBreak.SL_FIRST

        val tp = r.perTrade(SignalDirection.LONG, 100.0, plan, ExitRuleBacktestRunner.Touch.Tp(0.0), sl)
        assertTrue(tp.netPnlPct > 0.0 && !tp.unresolved && tp.rMultiple != null, "TP ⇒ realized win, resolved, R defined")

        val un = r.perTrade(SignalDirection.LONG, 100.0, plan, ExitRuleBacktestRunner.Touch.Unresolved(0.0, 100.0), sl)
        assertTrue(un.unresolved && un.netPnlPct < 0.0, "unresolved marked to entry ⇒ flagged + small fee loss")

        val zeroRisk = r.perTrade(
            SignalDirection.LONG, 100.0,
            ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 100.0, targetPrice = 104.0),
            ExitRuleBacktestRunner.Touch.Tp(0.0), sl,
        )
        assertNull(zeroRisk.rMultiple, "zero stop distance ⇒ no risk normalization")
    }

    // ---- Breakeven-ratchet exit (simulateBreakevenRatchet) ----

    // LONG entry 100, plan SL 98 / TP 110 ⇒ risk = 2 (2%), so +1R favorable = price 102; lockR=0 ⇒ breakeven stop = 100.
    private val ratchetPlan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 98.0, targetPrice = 110.0)
    private fun pc(i: Int, high: Double, low: Double, close: Double) = candle(i * 5 * 60_000L, high = high, low = low, close = close, interval = "5")

    @Test
    fun `ratchet cuts a would-be full-stop loss to a breakeven exit`() {
        val r = runner(cfg(), EmptyProvider)
        // c0 closes at 102 (+1R) without touching SL/TP ⇒ stop ratchets to 100 next candle.
        // c1 dips to 99 (below breakeven 100, above original 98) ⇒ ratchet exits at 100; static survives.
        // c2 dips to 97 (below original 98) ⇒ static takes the full stop. Ratchet already exited flat at c1.
        val path = listOf(
            pc(0, high = 102.0, low = 100.0, close = 102.0),
            pc(1, high = 101.0, low = 99.0, close = 99.5),
            pc(2, high = 98.0, low = 97.0, close = 97.5),
        )
        val ratchet = r.simulateBreakevenRatchet(SignalDirection.LONG, 100.0, ratchetPlan, path, triggerR = 1.0, lockR = 0.0)
        val static = r.perTrade(SignalDirection.LONG, 100.0, ratchetPlan, r.simulate(SignalDirection.LONG, 100.0, ratchetPlan, path), ExitRuleBacktestRunner.TieBreak.SL_FIRST)

        assertTrue(static.netPnlPct < -1.5, "static takes the full ~2% stop, got ${static.netPnlPct}")
        assertTrue(ratchet.realized.netPnlPct in -0.5..0.0, "ratchet exits at breakeven (≈ fee loss), got ${ratchet.realized.netPnlPct}")
        assertTrue(ratchet.realized.netPnlPct > static.netPnlPct, "ratchet must beat static here (it cut the loss)")
        assertFalse(ratchet.realized.unresolved, "ratchet resolved at the breakeven stop")
        assertEquals(ExitRuleBacktestRunner.RatchetExit.RATCHETED_STOP, ratchet.exit, "exited at the ratcheted (breakeven) stop")
    }

    @Test
    fun `ratchet never triggers on a pure loser and equals the static full stop`() {
        val r = runner(cfg(), EmptyProvider)
        // Straight down to the original stop, never reaching +1R (close never >= 102) ⇒ no ratchet.
        val path = listOf(pc(0, high = 99.5, low = 97.0, close = 98.0))
        val ratchet = r.simulateBreakevenRatchet(SignalDirection.LONG, 100.0, ratchetPlan, path, triggerR = 1.0, lockR = 0.0)
        val static = r.perTrade(SignalDirection.LONG, 100.0, ratchetPlan, r.simulate(SignalDirection.LONG, 100.0, ratchetPlan, path), ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        assertEquals(static.netPnlPct, ratchet.realized.netPnlPct, 1e-9, "no trigger ⇒ ratchet must equal the static full stop")
        assertEquals(ExitRuleBacktestRunner.RatchetExit.ORIGINAL_STOP, ratchet.exit, "no ratchet ⇒ exits at the original stop")
    }

    @Test
    fun `ratchet still lets a clean run hit take-profit`() {
        val r = runner(cfg(), EmptyProvider)
        // First candle runs straight to TP (110) without a pullback ⇒ both arms win at the TP.
        val path = listOf(pc(0, high = 110.0, low = 100.0, close = 109.0))
        val ratchet = r.simulateBreakevenRatchet(SignalDirection.LONG, 100.0, ratchetPlan, path, triggerR = 1.0, lockR = 0.0)
        val static = r.perTrade(SignalDirection.LONG, 100.0, ratchetPlan, r.simulate(SignalDirection.LONG, 100.0, ratchetPlan, path), ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        assertTrue(ratchet.realized.netPnlPct > 9.0, "TP win ≈ +10% minus costs, got ${ratchet.realized.netPnlPct}")
        assertEquals(static.netPnlPct, ratchet.realized.netPnlPct, 1e-9, "an unbroken run to TP is identical in both arms")
        assertEquals(ExitRuleBacktestRunner.RatchetExit.TAKE_PROFIT, ratchet.exit, "clean run ⇒ take-profit")
    }

    @Test
    fun `after ratcheting a both-touch candle resolves SL-first at the breakeven stop`() {
        val r = runner(cfg(), EmptyProvider)
        // c0 triggers the ratchet (close 102, stop→100). c1 straddles BOTH the breakeven stop (low 99 ≤ 100)
        // and the TP (high 111 ≥ 110) ⇒ pessimistic SL-first ⇒ exit at the breakeven stop, not the TP.
        val path = listOf(
            pc(0, high = 102.0, low = 100.0, close = 102.0),
            pc(1, high = 111.0, low = 99.0, close = 105.0),
        )
        val ratchet = r.simulateBreakevenRatchet(SignalDirection.LONG, 100.0, ratchetPlan, path, triggerR = 1.0, lockR = 0.0)
        assertTrue(ratchet.realized.netPnlPct in -0.5..0.0, "SL-first ⇒ breakeven exit (≈ fee loss), not the +10% TP; got ${ratchet.realized.netPnlPct}")
        assertEquals(ExitRuleBacktestRunner.RatchetExit.RATCHETED_STOP, ratchet.exit, "both-touch after ratchet ⇒ ratcheted stop, not TP")
    }

    // ---- Test doubles ----

    private class FakeAnalysisResultRepository(private val results: List<AnalysisResult>) : AnalysisResultRepository {
        override suspend fun save(result: AnalysisResult) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<AnalysisResult> =
            results.filter { r -> symbol == null || r.signals.any { it.symbol == symbol } }.take(limit)
        override suspend fun findByCycleId(cycleId: String): List<AnalysisResult> = emptyList()
    }

    private object EmptyProvider : KlineProvider {
        override suspend fun getKlines(
            symbol: String, interval: String, limit: Int, category: String,
            startTimeMs: Long?, endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> = emptyList()
    }

    /**
     * Emulates the [KlineProvider] contract for tests: candles per interval (OLDEST→NEWEST), filtered to
     * `[startTimeMs, endTimeMs]` and capped to the most recent [limit] — exactly what backward pagination
     * consumes. Optionally throws for one symbol to exercise degraded handling.
     */
    private class FakeKlineProvider(
        private val byInterval: Map<String, List<MarketEvent.CandleUpdate>>,
        private val throwForSymbol: String? = null,
    ) : KlineProvider {
        override suspend fun getKlines(
            symbol: String, interval: String, limit: Int, category: String,
            startTimeMs: Long?, endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            if (symbol == throwForSymbol) error("simulated fetch failure for $symbol")
            val all = byInterval[interval] ?: return emptyList()
            return all
                .filter { c ->
                    val t = c.timestamp.toEpochMilliseconds()
                    (startTimeMs == null || t >= startTimeMs) && (endTimeMs == null || t <= endTimeMs)
                }
                .takeLast(limit)
        }
    }
}
