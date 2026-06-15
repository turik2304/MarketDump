package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class DecisionReplayRunnerTest {

    private val h1 = 3_600_000L

    private fun candle(
        ms: Long,
        close: Double,
        high: Double = close + 0.5,
        low: Double = close - 0.5,
        confirmed: Boolean = true,
        interval: String = "60",
    ) = MarketEvent.CandleUpdate(
        id = "c-$ms",
        timestamp = Instant.fromEpochMilliseconds(ms),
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

    // ---- pure feature math (verbatim parity with scripts/erchop_precheck.py) ----

    @Test
    fun `efficiency ratio is 1 for a clean trend and near 0 for a zigzag`() {
        val trend = (0..15).map { candle(it * h1, 100.0 + it) }
        assertEquals(1.0, ReplayFeatures.efficiencyRatio(trend, 10)!!, 1e-9)
        val zig = (0..15).map { candle(it * h1, if (it % 2 == 0) 100.0 else 101.0) }
        assertTrue(ReplayFeatures.efficiencyRatio(zig, 10)!! < 0.2)
    }

    @Test
    fun `choppiness is low for a clean trend and high for tight oscillation`() {
        val trend = (0..15).map { candle(it * h1, 100.0 + it, high = 100.0 + it + 0.1, low = 100.0 + it - 0.1) }
        assertTrue(ReplayFeatures.choppiness(trend, 14)!! < 40.0)
        val osc = (0..15).map { val c = if (it % 2 == 0) 100.0 else 102.0; candle(it * h1, c, high = 102.0, low = 100.0) }
        assertTrue(ReplayFeatures.choppiness(osc, 14)!! > 60.0)
    }

    @Test
    fun `feature math returns null with too few candles`() {
        val few = (0..4).map { candle(it * h1, 100.0 + it) }
        assertNull(ReplayFeatures.efficiencyRatio(few, 10))
        assertNull(ReplayFeatures.choppiness(few, 14))
    }

    @Test
    fun `trend slope and range reconstruct from the window`() {
        val up = (0..15).map { candle(it * h1, 100.0 + it, high = 100.0 + it + 0.2, low = 100.0 + it - 0.2) }
        assertTrue(ReplayFeatures.trendSlopePercent(up, 14)!! > 0.0) // rising closes
        assertTrue(ReplayFeatures.rangePercent(up, 14)!! > 0.0)
        val down = (0..15).map { candle(it * h1, 130.0 - it, high = 130.0 - it + 0.2, low = 130.0 - it - 0.2) }
        assertTrue(ReplayFeatures.trendSlopePercent(down, 14)!! < 0.0) // falling closes
        val few = (0..2).map { candle(it * h1, 100.0) }
        assertNull(ReplayFeatures.trendSlopePercent(few, 14))
        assertNull(ReplayFeatures.rangePercent(few, 14))
    }

    // ---- lookahead safety ----

    @Test
    fun `usableAtEntry excludes the entry-closing candle, future candles, and unconfirmed`() {
        val entry = 100 * h1
        val candles = buildList {
            for (k in 1..6) add(candle(entry - k * h1, 100.0)) // closes at entry-(k-1)*h1
            add(candle(entry - h1, 100.0, confirmed = false)) // unconfirmed near entry
            add(candle(entry + h1, 100.0)) // future
        }
        val usable = ReplayFeatures.usableAtEntry(candles, h1, entry)
        assertTrue(usable.all { it.timestamp.toEpochMilliseconds() + h1 <= entry - 60_000L })
        assertTrue(usable.all { it.confirmed })
        // k=1 closes exactly at entry → excluded; k=2..6 included = 5.
        assertEquals(5, usable.size)
    }

    // ---- subtractive scoring ----

    private fun sc(pnl: Double, r: Double, action: ReplayAction, day: Long) = ReplayMetrics.ScoredCase(
        ReplayCase(
            decisionId = "d", cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
            entryTimeMs = 0, entryPrice = 100.0, stopLossPrice = 99.0, targetPrice = 103.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl),
        ),
        action, r, ReplayFeatureSet(emptyMap()), day,
    )

    @Test
    fun `subtractive partition - vetoing a loser raises delta net-R and tracks retention`() {
        val scored = listOf(
            sc(2.0, 2.0, ReplayAction.TakeRecorded, 1),
            sc(-1.0, -1.0, ReplayAction.TakeRecorded, 2),
            sc(1.5, 1.5, ReplayAction.TakeRecorded, 3),
            sc(-3.0, -3.0, ReplayAction.Veto("loser"), 4),
        )
        val r = ReplayMetrics.evaluate(scored)
        assertEquals(4, r.baselineN)
        assertEquals(3, r.retainedN)
        assertEquals(1, r.vetoedN)
        assertEquals(2.5, r.candidateNetR, 1e-9) // 2 - 1 + 1.5 + 0
        assertEquals(-0.5, r.baselineNetR, 1e-9) // 2 - 1 + 1.5 - 3
        assertEquals(3.0, r.deltaNetRTotal, 1e-9) // -(-3)
        assertEquals(75.0, r.retentionPct, 1e-9)
    }

    @Test
    fun `all-vetoed keeps nothing and fails the gate`() {
        val r = ReplayMetrics.evaluate((1..4).map { sc(-1.0, -1.0, ReplayAction.Veto("x"), it.toLong()) })
        assertEquals(0, r.retainedN)
        assertEquals(0.0, r.candidateNetR, 1e-9)
        assertEquals(0.0, r.retentionPct, 1e-9)
        assertFalse(r.statisticalPass)
    }

    @Test
    fun `eval-only result is never promotion- or live-eligible`() {
        val r = ReplayMetrics.evaluate(listOf(sc(1.0, 1.0, ReplayAction.TakeRecorded, 1)))
        assertFalse(r.promotionEligible)
        assertFalse(r.liveEligible)
    }

    // ---- end-to-end through the runner with a fake provider (no network) ----

    private class FakeKlineProvider(private val candles: List<MarketEvent.CandleUpdate>) : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> = candles
    }

    @Test
    fun `runner end-to-end - zero-stop case is unscoreable, valid case is scored`() = runTest {
        val entry = 100 * h1
        val klines = (1..40).map { candle(entry - it * h1, 100.0 + it) } // ample pre-entry history
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(
                ReplayCase(
                    decisionId = "ok", cycleId = "c1", symbol = "BTCUSDT", direction = "LONG",
                    entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
                    positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                    outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 2.0),
                ),
                ReplayCase(
                    decisionId = "zerostop", cycleId = "c2", symbol = "BTCUSDT", direction = "LONG",
                    entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 100.0, targetPrice = 104.0,
                    positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                    outcome = ReplayOutcome(exitReason = "X", pnlPercent = 1.0),
                ),
            ),
        )
        val report = runner.run(fixture, ErChoppinessFilter(), "no discrimination expected")
        assertEquals(1, report.zeroStopUnscoreable)
        assertEquals(1, report.result.baselineN) // only the valid case is scoreable
        assertEquals("no discrimination expected", report.prediction)
    }

    // ---- RAG memory (Increment 1) end-to-end ----

    @Test
    fun `memory report-only run retrieves an earlier same-direction neighbor and keeps all trades`() = runTest {
        val entryA = 100 * h1
        val entryB = 200 * h1
        val klines = (1..40).map { candle(entryA - it * h1, 100.0 + it) } // ample pre-entry history for both cases
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        fun longCase(id: String, entryMs: Long, exitMs: Long, pnl: Double) = ReplayCase(
            decisionId = id, cycleId = "c-$id", symbol = "BTCUSDT", direction = "LONG",
            entryTimeMs = entryMs, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(
                exitReason = "X", pnlPercent = pnl, exitTimeMs = exitMs, outcomeCreatedAtMs = exitMs + 60_000,
            ),
        )
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(
                longCase("A", entryA, entryA + h1, 2.0),
                longCase("B", entryB, entryB + h1, -1.0),
            ),
        )
        val report = runner.run(fixture, RagMemoryPolicy(veto = false), "report-only smoke at N=2")
        val cov = report.memoryCoverage
        assertNotNull(cov)
        assertEquals(2, cov!!.queries)
        assertEquals(1, cov.queriesWithAnyNeighbor) // only B sees A; A's only candidate (B) closes in the future
        assertEquals(0, report.result.vetoedN) // report-only changes nothing
        assertEquals(2, report.result.retainedN)
    }

    @Test
    fun `memory run refuses (fail-loud) when a case lacks knowledge-time fields`() = runTest {
        val entry = 100 * h1
        val klines = (1..40).map { candle(entry - it * h1, 100.0 + it) }
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(
                ReplayCase(
                    decisionId = "legacy", cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
                    entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
                    positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                    outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 2.0), // no exit_time_ms / created
                ),
            ),
        )
        val ex = runCatching { runner.run(fixture, RagMemoryPolicy(veto = false), "expect refusal") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException, "expected IllegalArgumentException, got $ex")
        assertTrue(ex!!.message!!.contains("exit_time_ms"), "message should name the missing field: ${ex.message}")
    }

    @Test
    fun `report-only ragmemory suppresses the paired gate while veto mode keeps it`() = runTest {
        val entryA = 100 * h1
        val entryB = 200 * h1
        val klines = (1..40).map { candle(entryA - it * h1, 100.0 + it) }
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        fun longCase(id: String, entryMs: Long, exitMs: Long, pnl: Double) = ReplayCase(
            decisionId = id, cycleId = "c-$id", symbol = "BTCUSDT", direction = "LONG",
            entryTimeMs = entryMs, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl, exitTimeMs = exitMs, outcomeCreatedAtMs = exitMs + 60_000),
        )
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(longCase("A", entryA, entryA + h1, 2.0), longCase("B", entryB, entryB + h1, -1.0)),
        )

        val reportOnly = runner.run(fixture, RagMemoryPolicy(veto = false), "report-only")
        assertFalse(reportOnly.pairedGateApplicable)
        val roMd = reportOnly.render()
        assertTrue(roMd.contains("RAG memory retrieval & calibration"))
        assertFalse(roMd.contains("deltaNetRTotal"), "report-only must omit the paired Δnet-R gate")

        val vetoMode = runner.run(fixture, RagMemoryPolicy(veto = true), "veto mode")
        assertTrue(vetoMode.pairedGateApplicable)
        assertTrue(vetoMode.render().contains("deltaNetRTotal"), "veto mode keeps the paired gate")
    }

    @Test
    fun `ragmemory-discount run renders the paired gate and the drop-audit winners-losers tally`() = runTest {
        val entryA = 100 * h1
        val entryB = 200 * h1
        val klines = (1..40).map { candle(entryA - it * h1, 100.0 + it) }
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        fun longCase(id: String, entryMs: Long, exitMs: Long, pnl: Double) = ReplayCase(
            decisionId = id, cycleId = "c-$id", symbol = "BTCUSDT", direction = "LONG",
            entryTimeMs = entryMs, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl, exitTimeMs = exitMs, outcomeCreatedAtMs = exitMs + 60_000),
        )
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(longCase("A", entryA, entryA + h1, 2.0), longCase("B", entryB, entryB + h1, -1.0)),
        )
        // empty providers ⇒ conf null ⇒ discount fails open (0 dropped); we assert the WIRING + RENDER, not a veto
        // (the decide() logic is covered exhaustively by RagMemoryDiscountPolicyTest).
        val report = runner.run(fixture, RagMemoryDiscountPolicy(0.5, 0.58, 0.667), "discount smoke")
        assertTrue(report.pairedGateApplicable) // discount is NOT report-only
        val md = report.render()
        assertTrue(md.contains("deltaNetRTotal"), "discount keeps the paired Δnet-R gate")
        assertTrue(md.contains("winners /") && md.contains("losers"), "drop-audit shows the winners/losers tally")
        assertTrue(md.contains("ragmemory-discount(k=0.5"), "policy name carries k + thresholds in the report")
    }

    @Test
    fun `dropAudit counts vetoed winners and losers, ignoring kept trades`() {
        val scored = listOf(
            sc(2.0, 2.0, ReplayAction.Veto("w"), 1), // vetoed winner
            sc(-1.0, -1.0, ReplayAction.Veto("l1"), 2), // vetoed loser
            sc(-3.0, -3.0, ReplayAction.Veto("l2"), 3), // vetoed loser
            sc(1.5, 1.5, ReplayAction.TakeRecorded, 4), // kept ⇒ ignored
        )
        val a = ReplayMetrics.dropAudit(scored)
        assertEquals(1, a.droppedWinners)
        assertEquals(2, a.droppedLosers)
        assertEquals(3, a.total)
    }

    // ---- trend-align (Loop 34) ----

    private fun scDir(dir: String, pnl: Double, r: Double, action: ReplayAction, day: Long) = ReplayMetrics.ScoredCase(
        ReplayCase(
            decisionId = "d", cycleId = "c", symbol = "BTCUSDT", direction = dir,
            entryTimeMs = 0, entryPrice = 100.0, stopLossPrice = 99.0, targetPrice = 103.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl),
        ),
        action, r, ReplayFeatureSet(emptyMap()), day,
    )

    @Test
    fun `dropAuditByDirection splits vetoed winners and losers per side, ignoring kept trades`() {
        val scored = listOf(
            scDir("LONG", 2.0, 2.0, ReplayAction.Veto("lw"), 1), // LONG vetoed winner
            scDir("LONG", -1.0, -1.0, ReplayAction.Veto("ll"), 2), // LONG vetoed loser
            scDir("SHORT", -2.0, -2.0, ReplayAction.Veto("sl"), 3), // SHORT vetoed loser
            scDir("SHORT", 1.5, 1.5, ReplayAction.TakeRecorded, 4), // kept ⇒ ignored
        )
        val a = ReplayMetrics.dropAuditByDirection(scored)
        assertEquals(1, a.longDroppedWinners)
        assertEquals(1, a.longDroppedLosers)
        assertEquals(0, a.shortDroppedWinners)
        assertEquals(1, a.shortDroppedLosers)
        assertEquals(2, a.longTotal)
        assertEquals(1, a.shortTotal)
    }

    @Test
    fun `trend-align run vetoes the counter-trend side and renders the gate, per-side audit, and persisted caveat`() = runTest {
        val entry = 100 * h1
        // closes 140 (oldest) -> 101 (newest) in time order ⇒ a clean DOWNTREND ⇒ 4h slope < 0.
        val klines = (1..40).map { candle(entry - it * h1, 100.0 + it) }
        val runner = DecisionReplayRunner(FakeKlineProvider(klines))
        fun case(id: String, dir: String, pnl: Double) = ReplayCase(
            decisionId = id, cycleId = "c-$id", symbol = "BTCUSDT", direction = dir,
            entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
            positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
            outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl),
        )
        // LONG into a downtrend = counter-trend ⇒ vetoed; SHORT = with-trend ⇒ kept.
        val fixture = ReplayFixture(
            schemaVersion = 1,
            cases = listOf(case("longCounter", "LONG", -1.0), case("shortWith", "SHORT", 2.0)),
        )
        val report = runner.run(fixture, TrendAlignFilter(0.0), "trend-align smoke")
        assertTrue(report.pairedGateApplicable) // trend-align is a subtractive gate, not report-only
        assertEquals(1, report.result.vetoedN) // only the counter-trend LONG
        val md = report.render()
        assertTrue(md.contains("deltaNetRTotal"), "trend-align keeps the paired Δnet-R gate")
        assertTrue(md.contains("by direction:"), "per-side drop audit is rendered")
        assertTrue(md.contains("CAVEAT (trend-align"), "the one-regime/beta caveat is PERSISTED in report.md")
        assertTrue(md.contains("trend-align(margin=0.0"), "policy name carries the margin in the report")
    }
}
