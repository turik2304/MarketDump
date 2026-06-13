package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Instant

/**
 * Tests for the EVAL-ONLY value-of-restraint measure (Increment 2): rejection-reason classification + scope,
 * the two-sided restraint bootstraps (mean over rejected rows, day-sum over the full considered-day universe),
 * and an end-to-end runRestraint over a per-interval fake provider (no network, no DB) — gate-only filtering,
 * maturity/censoring skip, fresh re-sim (ignores recorded outcome), LONG/SHORT sign, determinism, eval-only,
 * empty-fixture guard, and v1/v2 fixture parse backward-compatibility.
 */
class RestraintTest {

    private val hourMs = 60L * 60_000L
    private val fiveMin = 300_000L

    // ---- reason classification + scope (pure) ----

    @Test
    fun `classify maps the DecisionEngine NoAction reason prefixes`() {
        assertEquals(RejectionClass.CONSENSUS_GATE, RejectionReasons.classify("Consensus 50% below minimum 67%"))
        assertEquals(RejectionClass.CONFIDENCE_GATE, RejectionReasons.classify("Average confidence 0.55 below minimum 0.58"))
        assertEquals(RejectionClass.ATR_UNAVAILABLE, RejectionReasons.classify("ATR exit unavailable: no candles"))
        assertEquals(RejectionClass.RISK_BLOCKED, RejectionReasons.classify("Risk assessment blocked: daily cap"))
        assertEquals(RejectionClass.REVERSAL_OR_OTHER, RejectionReasons.classify("Reversal skip: persistence not met"))
    }

    @Test
    fun `gate-only scope admits only the two conviction gates, all-directional admits everything`() {
        assertTrue(RejectionReasons.inScope(RejectionClass.CONSENSUS_GATE, RestraintScope.GATE_ONLY))
        assertTrue(RejectionReasons.inScope(RejectionClass.CONFIDENCE_GATE, RestraintScope.GATE_ONLY))
        assertFalse(RejectionReasons.inScope(RejectionClass.ATR_UNAVAILABLE, RestraintScope.GATE_ONLY))
        assertFalse(RejectionReasons.inScope(RejectionClass.RISK_BLOCKED, RestraintScope.GATE_ONLY))
        assertFalse(RejectionReasons.inScope(RejectionClass.REVERSAL_OR_OTHER, RestraintScope.GATE_ONLY))
        assertTrue(RejectionReasons.inScope(RejectionClass.ATR_UNAVAILABLE, RestraintScope.ALL_DIRECTIONAL))
        assertTrue(RejectionReasons.inScope(RejectionClass.REVERSAL_OR_OTHER, RestraintScope.ALL_DIRECTIONAL))
        assertEquals(RestraintScope.GATE_ONLY, RestraintScope.fromCli("gate-only"))
        assertEquals(RestraintScope.ALL_DIRECTIONAL, RestraintScope.fromCli("all-directional"))
    }

    // ---- restraint bootstraps (pure, deterministic) ----

    @Test
    fun `restraintMeanCi is deterministic and brackets the point estimate`() {
        val dayRs = listOf(1L to 1.0, 1L to -1.0, 2L to 2.0)
        val a = ReplayMetrics.restraintMeanCi(dayRs)
        val b = ReplayMetrics.restraintMeanCi(dayRs)
        assertEquals(a.lower, b.lower, 1e-12)
        assertEquals(a.upper, b.upper, 1e-12)
        assertEquals(2.0 / 3.0, a.point, 1e-9)
        assertEquals(3, a.n)
        assertTrue(a.lower <= a.point && a.point <= a.upper)
    }

    @Test
    fun `restraintDaySumCi totals over the full considered-day universe with zero-fill on non-rejection days`() {
        val considered = listOf(1L, 2L, 3L) // day 3 had NO rejected row ⇒ contributes 0
        val rejectedByDay = mapOf(1L to 0.5, 2L to -0.3)
        val ci = ReplayMetrics.restraintDaySumCi(considered, rejectedByDay)
        assertEquals(0.2, ci.point, 1e-9) // 0.5 + (-0.3) + 0
        assertEquals(3, ci.n) // n = considered days, not active days
        val ci2 = ReplayMetrics.restraintDaySumCi(considered, rejectedByDay)
        assertEquals(ci.lower, ci2.lower, 1e-12)
        assertEquals(ci.upper, ci2.upper, 1e-12)
    }

    @Test
    fun `restraint bootstraps use the supplied seed`() {
        val dayRs = (1L..12L).map { it to (if (it % 2 == 0L) -5.0 else 5.0) }
        val a = ReplayMetrics.restraintMeanCi(dayRs, seed = 1L)
        val b = ReplayMetrics.restraintMeanCi(dayRs, seed = 7L)
        assertTrue(a.lower != b.lower || a.upper != b.upper, "different seeds must change the resampled mean CI")
        val considered = (1L..12L).toList()
        val byDay = dayRs.toMap()
        val s1 = ReplayMetrics.restraintDaySumCi(considered, byDay, seed = 1L)
        val s7 = ReplayMetrics.restraintDaySumCi(considered, byDay, seed = 7L)
        assertTrue(s1.lower != s7.lower || s1.upper != s7.upper, "different seeds must change the day-sum CI")
    }

    @Test
    fun `runRestraint counts an in-scope rejected day in the universe even when its only row is skipped`() = runTest {
        // No klines ⇒ the single in-scope rejected row is skipped immature, but its UTC day must still be in the
        // considered-day universe (Codex P0), so consideredDays == 1 (not 0).
        val entry = 200 * hourMs
        val report = DecisionReplayRunner(MapKlineProvider(emptyMap())).runRestraint(
            naFixture(listOf(na("skipped", "LONG", entry))),
            "p", noFeeConfig(), 42L, horizonHours = 1, RestraintScope.GATE_ONLY,
        )
        assertEquals(1, report.inScopeN)
        assertEquals(1, report.skippedImmature)
        assertEquals(0, report.summary.scoreableN)
        assertEquals(1, report.consideredDays)
    }

    // ---- end-to-end runRestraint ----

    @Test
    fun `runRestraint scores gate-only rejected rows through the shared exit model and is eval-only`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, 100.0, 101.0, 99.0) }, // ATR 2% ⇒ SL98/TP104
                "5" to path(entry, horizonH = 1, firstHigh = 106.0, firstLow = 99.5), // LONG hits TP104
            ),
        )
        val fixture = naFixture(listOf(na("r1", "LONG", entry, recorded = 999.0)))
        val report = DecisionReplayRunner(provider)
            .runRestraint(fixture, "gate netR>=0", noFeeConfig(), seed = 42L, horizonHours = 1, scope = RestraintScope.GATE_ONLY)

        assertEquals(1, report.inScopeN)
        assertEquals(1, report.summary.scoreableN)
        assertEquals(2.0, report.summary.netR, 1e-9) // TP move 4% / stop 2% (no fees)
        assertEquals(report.summary.netR, report.totalCi.point, 1e-9) // policy delta == Σ rejected R
        assertEquals(report.summary.avgR, report.meanCi.point, 1e-9)
        assertFalse(report.promotionEligible)
        assertFalse(report.liveEligible)
        val md = report.render()
        assertTrue(md.contains("VALUE-OF-RESTRAINT"))
        assertTrue(md.contains("EVAL-ONLY"))
    }

    @Test
    fun `runRestraint gate-only filters out ATR-unavailable and risk-blocked rows, all-directional keeps them`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(emptyMap()) // klines irrelevant: scope counts precede the sim loop
        val rows = listOf(
            na("c", "LONG", entry, reason = "Consensus 50% below minimum 67%"),
            na("a", "LONG", entry, reason = "Average confidence 0.55 below minimum 0.58"),
            na("t", "LONG", entry, reason = "ATR exit unavailable: none"),
            na("k", "LONG", entry, reason = "Risk assessment blocked: cap"),
        )
        val runner = DecisionReplayRunner(provider)
        val gateOnly = runner.runRestraint(naFixture(rows), "p", noFeeConfig(), 42L, 1, RestraintScope.GATE_ONLY)
        assertEquals(2, gateOnly.inScopeN)
        assertEquals(2, gateOnly.outOfScope)
        val all = runner.runRestraint(naFixture(rows), "p", noFeeConfig(), 42L, 1, RestraintScope.ALL_DIRECTIONAL)
        assertEquals(4, all.inScopeN)
        assertEquals(0, all.outOfScope)
    }

    @Test
    fun `runRestraint skips rows whose forward klines do not cover the full horizon and scores matured rows`() = runTest {
        val mature = 100 * hourMs
        val immature = 105 * hourMs
        // Klines exist only up to ~101h ⇒ mature's 1h horizon is covered; immature's (ends 106h) is not.
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, 100.0, 101.0, 99.0) },
                "5" to path(mature, horizonH = 1, firstHigh = 106.0, firstLow = 99.5),
            ),
        )
        val report = DecisionReplayRunner(provider).runRestraint(
            naFixture(listOf(na("mature", "LONG", mature), na("immature", "LONG", immature))),
            "p", noFeeConfig(), 42L, horizonHours = 1, RestraintScope.GATE_ONLY,
        )
        assertEquals(2, report.inScopeN)
        assertEquals(1, report.skippedImmature)
        assertEquals(1, report.summary.scoreableN)
    }

    @Test
    fun `runRestraint re-simulates fresh and ignores the recorded hypothetical_outcome_percent`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, 100.0, 101.0, 99.0) },
                "5" to path(entry, horizonH = 1, firstHigh = 100.5, firstLow = 90.0), // hits SL98 ⇒ a LOSS
            ),
        )
        // Recorded says +999% (absurd) — must be ignored; the sim derives a loss from klines.
        val report = DecisionReplayRunner(provider).runRestraint(
            naFixture(listOf(na("loss", "LONG", entry, recorded = 999.0))),
            "p", noFeeConfig(), 42L, 1, RestraintScope.GATE_ONLY,
        )
        assertEquals(1, report.summary.scoreableN)
        assertTrue(report.summary.netR < 0.0, "sim must reflect the SL loss from klines, not the +999 recorded value")
        val row = report.rows.first()
        assertNotNull(row.r)
        assertTrue(row.r!! < 0.0)
        assertEquals(999.0, row.recordedOutcomePct) // carried as a diagnostic only
    }

    @Test
    fun `runRestraint direction flips sign on the same path`() = runTest {
        val entry = 100 * hourMs
        val provider = MapKlineProvider(
            mapOf(
                "60" to (60 until 100).map { hourCandle(it * hourMs, 100.0, 101.0, 99.0) },
                "5" to path(entry, horizonH = 1, firstHigh = 106.0, firstLow = 99.5), // rises: LONG TP, SHORT SL
            ),
        )
        val report = DecisionReplayRunner(provider).runRestraint(
            naFixture(listOf(na("long", "LONG", entry), na("short", "SHORT", entry))),
            "p", noFeeConfig(), 42L, 1, RestraintScope.ALL_DIRECTIONAL,
        )
        val longR = report.rows.first { it.nonActionId == "long" }.r
        val shortR = report.rows.first { it.nonActionId == "short" }.r
        assertNotNull(longR); assertNotNull(shortR)
        assertTrue(longR!! > 0.0, "LONG hits TP on a rising path")
        assertTrue(shortR!! < 0.0, "SHORT hits SL on the same rising path")
    }

    @Test
    fun `runRestraint is deterministic across identical runs`() = runTest {
        val entry = 100 * hourMs
        val klines = mapOf(
            "60" to (60 until 100).map { hourCandle(it * hourMs, 100.0, 101.0, 99.0) },
            "5" to path(entry, horizonH = 1, firstHigh = 106.0, firstLow = 99.5),
        )
        val fx = naFixture(listOf(na("r1", "LONG", entry)), cases = listOf(takenCase("t1", entry + 24 * hourMs)))
        val md1 = DecisionReplayRunner(MapKlineProvider(klines)).runRestraint(fx, "p", noFeeConfig(), 42L, 1, RestraintScope.GATE_ONLY).render()
        val md2 = DecisionReplayRunner(MapKlineProvider(klines)).runRestraint(fx, "p", noFeeConfig(), 42L, 1, RestraintScope.GATE_ONLY).render()
        assertEquals(md1, md2)
    }

    @Test
    fun `runRestraint requires a non_actions section`() = runTest {
        val ex = assertThrows<IllegalArgumentException> {
            DecisionReplayRunner(MapKlineProvider(emptyMap()))
                .runRestraint(naFixture(emptyList()), "p", noFeeConfig(), 42L, 1, RestraintScope.GATE_ONLY)
        }
        assertTrue(ex.message!!.contains("non_actions"))
    }

    // ---- fixture parse backward-compatibility ----

    @Test
    fun `legacy v1 fixture (no non_actions) parses with an empty non_actions list`() {
        val v1 = """{"schema_version":1,"cases":[]}"""
        val fx = ReplayFixture.parse(v1)
        assertEquals(1, fx.schemaVersion)
        assertTrue(fx.nonActions.isEmpty())
    }

    @Test
    fun `v2 fixture parses the non_actions section`() {
        val v2 = """
            {"schema_version":2,"non_actions_total":3,"excluded_non_actions_neutral_or_no_entry":1,
             "non_actions":[
               {"non_action_id":"na1","symbol":"BTCUSDT","considered_direction":"LONG",
                "rejection_reason":"Consensus 50% below minimum 67%","signal_confidence":0.5,
                "entry_time_ms":1000,"hypothetical_entry_price":100.0}
             ],"cases":[]}
        """.trimIndent()
        val fx = ReplayFixture.parse(v2)
        assertEquals(2, fx.schemaVersion)
        assertEquals(1, fx.nonActions.size)
        assertEquals(3, fx.nonActionsTotal)
        assertEquals(1, fx.excludedNonActionsNeutralOrNoEntry)
        val na = fx.nonActions.first()
        assertEquals("na1", na.nonActionId)
        assertEquals("LONG", na.consideredDirection)
        assertEquals(100.0, na.hypotheticalEntryPrice)
        assertEquals(null, na.hypotheticalOutcomePercent) // optional, absent ⇒ null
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

    private fun na(
        id: String,
        dir: String,
        entry: Long,
        reason: String = "Consensus 50% below minimum 67%",
        entryPrice: Double = 100.0,
        recorded: Double? = null,
    ) = ReplayNonAction(
        nonActionId = id, symbol = "BTCUSDT", consideredDirection = dir, rejectionReason = reason,
        signalConfidence = 0.5, entryTimeMs = entry, hypotheticalEntryPrice = entryPrice,
        hypotheticalOutcomePercent = recorded, reviewedAtMs = null,
    )

    private fun takenCase(id: String, entry: Long) = ReplayCase(
        decisionId = id, cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
        entryTimeMs = entry, entryPrice = 100.0, stopLossPrice = 98.0, targetPrice = 104.0,
        positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
        outcome = ReplayOutcome(exitReason = "TAKE_PROFIT", pnlPercent = 4.0),
    )

    private fun naFixture(nonActions: List<ReplayNonAction>, cases: List<ReplayCase> = emptyList()) =
        ReplayFixture(
            schemaVersion = ReplayFixture.SCHEMA_VERSION,
            generatedAtUtc = "2026-06-13T00:00:00Z",
            cases = cases,
            nonActions = nonActions,
        )

    /** 5m path from [entry] spanning the full [horizonH] (so the row is MATURE); the first candle uses the given
     * high/low (to engineer TP/SL), the rest are flat (never touch SL98/TP104). */
    private fun path(entry: Long, horizonH: Int, firstHigh: Double, firstLow: Double): List<MarketEvent.CandleUpdate> {
        val end = entry + horizonH * hourMs
        return generateSequence(entry) { it + fiveMin }
            .takeWhile { it <= end }
            .mapIndexed { i, ms ->
                if (i == 0) fiveMinCandle(ms, 100.0, firstHigh, firstLow) else fiveMinCandle(ms, 100.0, 100.4, 99.6)
            }
            .toList()
    }

    private fun hourCandle(ms: Long, close: Double, high: Double, low: Double) =
        candle(ms, "60", open = close, high = high, low = low, close = close)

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
