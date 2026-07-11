package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Deterministic scenario tests for the chronological state machine — PreparedPoints are hand-built
 * (no klines, no network): each carries a fabricated [ReplayForwardSimulator.DirectionalSim] whose
 * full-path outcome + knowable-at timestamp drive the settle/occupancy/whipsaw/halt behavior.
 */
class ChronologicalReplaySimulatorTest {

    private val hourMs = 3_600_000L

    private fun profile(
        antiWhipsaw: Boolean = true,
        cooldownMinutes: Int = 60,
        shadow: Boolean = true,
    ) = ChronologicalReplaySimulator.ChronoProfile(
        cycleMinutes = 120,
        cooldownMinutes = cooldownMinutes,
        antiWhipsawEnabled = antiWhipsaw,
        antiWhipsawStopCountThreshold = 3,
        antiWhipsawLookbackCycles = 4,   // 8h lookback at 120m cycles
        antiWhipsawCooldownCycles = 2,   // 4h cooldown
        maxDailyLossPercent = 3.0,
        maxWeeklyLossPercent = 7.0,
        maxRiskPerTradePercent = 1.0,    // dailyCapR = 3R, weeklyCapR = 7R
        reversalShadowMode = shadow,
    )

    /** A sim resolving with [r] (win when r>0, stop-loss when r<0) knowable at [knownAtMs]. */
    private fun sim(r: Double, knownAtMs: Long?, unresolved: Boolean = false): ReplayForwardSimulator.DirectionalSim {
        val plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 99.0, targetPrice = 101.6)
        val touch: ExitRuleBacktestRunner.Touch = when {
            unresolved -> ExitRuleBacktestRunner.Touch.Unresolved(0.5, 100.0 + r)
            r > 0.0 -> ExitRuleBacktestRunner.Touch.Tp(0.2)
            else -> ExitRuleBacktestRunner.Touch.Sl(1.0)
        }
        val realized = ExitRuleBacktestRunner.RealizedTrade(
            netPnlPct = r, // 1R == 1% at this plan; good enough for scenario arithmetic
            rMultiple = r,
            maePct = 0.5,
            unresolved = unresolved,
        )
        return ReplayForwardSimulator.DirectionalSim(
            plan = plan,
            horizonRealized = realized,
            fullTimed = ExitRuleBacktestRunner.TimedTouch(touch, knownAtMs),
            fullRealized = realized,
        )
    }

    private fun point(
        key: String,
        symbol: String,
        signalMs: Long,
        long: ReplayForwardSimulator.DirectionalSim? = null,
        short: ReplayForwardSimulator.DirectionalSim? = null,
    ) = ReplayForwardSimulator.PreparedPoint(
        pointKey = key,
        symbol = symbol,
        signalTimeMs = signalMs,
        utcDay = signalMs / 86_400_000L,
        entryPrice = 100.0,
        entryOpenAtMs = signalMs,
        long = long,
        short = short,
        skippedReason = null,
    )

    private fun run(
        points: List<ReplayForwardSimulator.PreparedPoint>,
        prof: ChronologicalReplaySimulator.ChronoProfile = profile(),
        pick: (ReplayForwardSimulator.PreparedPoint) -> SignalDirection? = { SignalDirection.LONG },
    ) = ChronologicalReplaySimulator(prof).run("test-arm", points, pick, MarketChronoEntry)

    @Test
    fun `occupancy blocks a second same-symbol entry until the first exit is knowable`() {
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = 1.6, knownAtMs = 3 * hourMs))
        val p2 = point("c2:BTCUSDT", "BTCUSDT", signalMs = 2 * hourMs, long = sim(r = 1.0, knownAtMs = 5 * hourMs))
        val p3 = point("c3:BTCUSDT", "BTCUSDT", signalMs = 4 * hourMs, long = sim(r = 1.0, knownAtMs = 9 * hourMs))
        val res = run(listOf(p1, p2, p3))
        // p2 lands while p1 is open (exit knowable 3h) → occupied. p3 at 4h: p1 settled, but the
        // open-anchored 60m cooldown from p1's open at 0h has long passed → trades.
        assertEquals(2, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.OCCUPIED])
        assertEquals(listOf("c1:BTCUSDT", "c3:BTCUSDT"), res.trades.map { it.pointKey })
        // Picks carry realized r for traded points and 0 for the suppressed one.
        assertEquals(1.6, res.picks.first { it.pointId == "c1:BTCUSDT" }.r)
        assertEquals(0.0, res.picks.first { it.pointId == "c2:BTCUSDT" }.r)
        assertNull(res.picks.first { it.pointId == "c2:BTCUSDT" }.direction)
    }

    @Test
    fun `an opposite signal while holding is reversal-suppressed, never flipped`() {
        val p1 = point("c1:ETHUSDT", "ETHUSDT", signalMs = 0, long = sim(r = 1.6, knownAtMs = 6 * hourMs))
        val p2 = point(
            "c2:ETHUSDT", "ETHUSDT", signalMs = 2 * hourMs,
            long = sim(r = 1.0, knownAtMs = 8 * hourMs), short = sim(r = 1.0, knownAtMs = 8 * hourMs),
        )
        val res = run(listOf(p1, p2)) { p -> if (p.pointKey == "c1:ETHUSDT") SignalDirection.LONG else SignalDirection.SHORT }
        assertEquals(1, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.REVERSAL_SUPPRESSED])
        assertNull(res.suppressionCounts[ChronologicalReplaySimulator.Suppression.OCCUPIED])
    }

    @Test
    fun `open-anchored cooldown blocks a fresh entry after a fast exit`() {
        // p1 opens at 0 and exits quickly (30m); p2 at 45m is flat but within the 60m OPEN cooldown.
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = -1.0, knownAtMs = 30 * 60_000L))
        val p2 = point("c2:BTCUSDT", "BTCUSDT", signalMs = 45 * 60_000L, long = sim(r = 1.0, knownAtMs = 2 * hourMs))
        val res = run(listOf(p1, p2), prof = profile(antiWhipsaw = false))
        assertEquals(1, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.OPEN_COOLDOWN])
    }

    @Test
    fun `whipsaw symbol cooldown blocks re-entry after a simulated stop`() {
        // Stop close at 1h; whipsaw cooldown = 4h ⇒ a 3h same-symbol signal is blocked, a 6h signal passes.
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = -1.0, knownAtMs = 1 * hourMs))
        val p2 = point("c2:BTCUSDT", "BTCUSDT", signalMs = 3 * hourMs, long = sim(r = 1.0, knownAtMs = 5 * hourMs))
        val p3 = point("c3:BTCUSDT", "BTCUSDT", signalMs = 6 * hourMs, long = sim(r = 1.0, knownAtMs = 12 * hourMs))
        val res = run(listOf(p1, p2, p3))
        assertEquals(2, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.WHIPSAW_SYMBOL_COOLDOWN])
        assertTrue(res.trades.first { it.pointKey == "c1:BTCUSDT" }.wasStop)
    }

    @Test
    fun `global breaker halts ALL symbols after a cross-symbol stop cluster`() {
        // Three stops (2 BTC + 1 ETH) closing within the 8h lookback trip the breaker (threshold 3);
        // a 4th signal on a THIRD symbol inside the 4h breaker cooldown is blocked.
        val prof = profile(cooldownMinutes = 0)
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = -1.0, knownAtMs = 1 * hourMs))
        val p2 = point("c2:ETHUSDT", "ETHUSDT", signalMs = 0, long = sim(r = -1.0, knownAtMs = 2 * hourMs))
        val p3 = point("c3:BTCUSDT", "BTCUSDT", signalMs = 6 * hourMs, long = sim(r = -1.0, knownAtMs = 7 * hourMs))
        val p4 = point("c4:SOLUSDT", "SOLUSDT", signalMs = 8 * hourMs, long = sim(r = 1.0, knownAtMs = 20 * hourMs))
        val res = run(listOf(p1, p2, p3, p4), prof = prof)
        assertEquals(3, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.WHIPSAW_GLOBAL_BREAKER])
    }

    @Test
    fun `daily loss halt uses a ROLLING 24h window with the live STRICT threshold`() {
        // Three -1.1R stops close at 1/2/3h (rolling sum -3.3 < -3 STRICTLY): a 4h signal is halted.
        // The window ROLLS (not calendar-buckets): at 28h every stop is >24h old → trades again.
        // antiWhipsaw off + zero cooldown isolate the halt gate; separate symbols dodge occupancy.
        val prof = profile(antiWhipsaw = false, cooldownMinutes = 0)
        val mk = { i: Int, sym: String, sig: Long, r: Double, known: Long ->
            point("c$i:$sym", sym, signalMs = sig, long = sim(r = r, knownAtMs = known))
        }
        val res = run(
            listOf(
                mk(1, "AUSDT", 0, -1.1, 1 * hourMs),
                mk(2, "BUSDT", 0, -1.1, 2 * hourMs),
                mk(3, "CUSDT", 0, -1.1, 3 * hourMs),
                mk(4, "DUSDT", 4 * hourMs, 1.0, 5 * hourMs),      // rolling -3.3 < -3 → halted
                mk(5, "EUSDT", 28 * hourMs, 1.0, 30 * hourMs),    // all stops aged out of 24h → trades
            ),
            prof = prof,
        )
        assertEquals(4, res.trades.size)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.DAILY_LOSS_HALT])
    }

    @Test
    fun `an exactly-at-cap rolling loss does NOT halt (live strict threshold)`() {
        val prof = profile(antiWhipsaw = false, cooldownMinutes = 0)
        val mk = { i: Int, sym: String, sig: Long, r: Double, known: Long ->
            point("c$i:$sym", sym, signalMs = sig, long = sim(r = r, knownAtMs = known))
        }
        // Exactly -3.0R in the window: live RiskManagerImpl uses `< -cap` strictly → NOT halted.
        val res = run(
            listOf(
                mk(1, "AUSDT", 0, -1.0, 1 * hourMs),
                mk(2, "BUSDT", 0, -1.0, 2 * hourMs),
                mk(3, "CUSDT", 0, -1.0, 3 * hourMs),
                mk(4, "DUSDT", 4 * hourMs, 1.0, 5 * hourMs),
            ),
            prof = prof,
        )
        assertEquals(4, res.trades.size)
        assertNull(res.suppressionCounts[ChronologicalReplaySimulator.Suppression.DAILY_LOSS_HALT])
    }

    @Test
    fun `a tiny-move TP that nets negative after fees is NOT a stop for the whipsaw state`() {
        // Touch is Tp but netPnl < 0 (fees) — must NOT feed whipsaw (stop = touch type, not PnL sign).
        val prof = profile(cooldownMinutes = 0)
        val tinyTp = ReplayForwardSimulator.DirectionalSim(
            plan = ExitRuleBacktestRunner.ExitPlan(stopLossPrice = 99.0, targetPrice = 100.05),
            horizonRealized = ExitRuleBacktestRunner.RealizedTrade(-0.02, -0.02, 0.1, unresolved = false),
            fullTimed = ExitRuleBacktestRunner.TimedTouch(ExitRuleBacktestRunner.Touch.Tp(0.1), 1 * hourMs),
            fullRealized = ExitRuleBacktestRunner.RealizedTrade(-0.02, -0.02, 0.1, unresolved = false),
        )
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = tinyTp)
        // A same-symbol signal 3h later: if the tiny TP were misclassified as a stop, the 4h whipsaw
        // cooldown would block it. It must trade.
        val p2 = point("c2:BTCUSDT", "BTCUSDT", signalMs = 3 * hourMs, long = sim(r = 1.0, knownAtMs = 5 * hourMs))
        val res = run(listOf(p1, p2), prof = prof)
        assertEquals(2, res.trades.size)
        assertTrue(res.trades.none { it.wasStop })
        assertNull(res.suppressionCounts[ChronologicalReplaySimulator.Suppression.WHIPSAW_SYMBOL_COOLDOWN])
    }

    @Test
    fun `open positions stay occupied past the scoring horizon and settle on the full path`() {
        // p1's exit is knowable only at 60h (beyond a 48h horizon) — p2 at 50h is still occupancy-blocked,
        // and p1 settles with its FULL-path realized outcome (not an invented 48h unresolved mark).
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = 1.6, knownAtMs = 60 * hourMs))
        val p2 = point("c2:BTCUSDT", "BTCUSDT", signalMs = 50 * hourMs, long = sim(r = 1.0, knownAtMs = 70 * hourMs))
        val res = run(listOf(p1, p2))
        assertEquals(1, res.trades.size)
        assertEquals(1.6, res.trades[0].r)
        assertEquals(60 * hourMs, res.trades[0].closedAtMs)
        assertEquals(1, res.suppressionCounts[ChronologicalReplaySimulator.Suppression.OCCUPIED])
    }

    @Test
    fun `unresolved-at-cutoff positions settle at their mark and are counted`() {
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = 0.3, knownAtMs = 10 * hourMs, unresolved = true))
        val res = run(listOf(p1))
        assertEquals(1, res.trades.size)
        assertTrue(res.trades[0].unresolved)
        assertEquals(1, res.unresolvedOpenAtCutoff)
        // An unresolved mark is NOT a stop — it must not feed the whipsaw state.
        assertTrue(res.trades.none { it.wasStop })
    }

    @Test
    fun `maxDrawdownR tracks the closed-equity trough`() {
        val prof = profile(antiWhipsaw = false, cooldownMinutes = 0)
        val mk = { i: Int, sym: String, sig: Long, r: Double, known: Long ->
            point("c$i:$sym", sym, signalMs = sig, long = sim(r = r, knownAtMs = known))
        }
        // +1.6, then -1, -1 (DD 2.0 from peak 1.6), then +1. Different symbols/days to dodge other gates.
        val res = run(
            listOf(
                mk(1, "AUSDT", 0, 1.6, 1 * hourMs),
                mk(2, "BUSDT", 26 * hourMs, -1.0, 27 * hourMs),
                mk(3, "CUSDT", 52 * hourMs, -1.0, 53 * hourMs),
                mk(4, "DUSDT", 78 * hourMs, 1.0, 79 * hourMs),
            ),
            prof = prof,
        )
        assertEquals(4, res.trades.size)
        assertEquals(2.0, res.maxDrawdownR, 1e-9)
        assertEquals(0.6, res.netR, 1e-9)
    }

    @Test
    fun `a profile with reversalShadowMode=false is refused for the shadow-suppression model`() {
        val p1 = point("c1:BTCUSDT", "BTCUSDT", signalMs = 0, long = sim(r = 1.0, knownAtMs = 1 * hourMs))
        assertThrows(IllegalArgumentException::class.java) {
            run(listOf(p1), prof = profile(shadow = false))
        }
    }

}
