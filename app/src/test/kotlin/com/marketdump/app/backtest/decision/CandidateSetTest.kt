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
 * Tests for the EVAL-ONLY candidate-set backtest (Loop 36): the pure consensus-gate reconstruction
 * ([CandidateGate], mirroring DecisionEngineImpl + ProviderVoteResolver) and an end-to-end [DecisionReplayRunner.runCandidateSet]
 * with a per-interval fake provider — strategy net-R, the RESTRAINT/SELECTION paired ΔnetR, the uniform
 * scoreable-set (ATR-unavailable / population-excluded points dropped for ALL strategies), and eval-only flags.
 */
class CandidateSetTest {

    private val hourMs = 60L * 60_000L
    private val fiveMin = 300_000L

    // ---- pure: resolveProvider (verbatim ProviderVoteResolver semantics) ----

    @Test
    fun `resolveProvider counts the directional majority and averages matching-direction confidence`() {
        val v = CandidateGate.resolveProvider(provider("anthropic", sig("LONG", 0.8), sig("LONG", 0.6), sig("SHORT", 0.9)))
        assertEquals(SignalDirection.LONG, v.direction)
        assertNotNull(v.avgMatchingConf)
        assertEquals(0.7, v.avgMatchingConf!!, 1e-9) // (0.8 + 0.6) / 2 — only the matching LONG signals
    }

    @Test
    fun `resolveProvider is NEUTRAL on a tie and null with no signals`() {
        assertEquals(SignalDirection.NEUTRAL, CandidateGate.resolveProvider(provider("g", sig("LONG", 0.7), sig("SHORT", 0.7))).direction)
        assertEquals(SignalDirection.NEUTRAL, CandidateGate.resolveProvider(provider("g", sig("NEUTRAL", 0.5))).direction)
        val none = CandidateGate.resolveProvider(provider("g"))
        assertNull(none.direction)
        assertNull(none.avgMatchingConf)
    }

    // ---- pure: majorityDirection = population gate (>=2 resolved + non-tied) ----

    @Test
    fun `majorityDirection requires at least two resolved providers and a strict majority`() {
        assertNull(CandidateGate.majorityDirection(listOf(vote("a", SignalDirection.LONG, 0.8))), "single provider ⇒ not actionable")
        assertNull(
            CandidateGate.majorityDirection(listOf(vote("a", SignalDirection.LONG, 0.8), vote("b", SignalDirection.SHORT, 0.8))),
            "LONG/SHORT tie ⇒ no majority",
        )
        assertEquals(
            SignalDirection.LONG,
            CandidateGate.majorityDirection(
                listOf(vote("a", SignalDirection.LONG, 0.8), vote("b", SignalDirection.LONG, 0.8), vote("c", SignalDirection.NEUTRAL, null)),
            ),
            "2 LONG + 1 NEUTRAL ⇒ LONG majority (NEUTRAL counts toward the total, never wins)",
        )
    }

    // ---- pure: consensusVote = majority + ratio gate (NEUTRALs in denominator) + agreeing-conf gate ----

    @Test
    fun `consensusVote passes a clean high-conf majority`() {
        val votes = listOf(vote("a", SignalDirection.LONG, 0.8), vote("b", SignalDirection.LONG, 0.8), vote("c", SignalDirection.LONG, 0.8))
        assertEquals(SignalDirection.LONG, CandidateGate.consensusVote(votes, minConsensusRatio = 2.0 / 3.0, minAvgConfidence = 0.6))
    }

    @Test
    fun `consensusVote keeps NEUTRALs in the ratio denominator`() {
        // 2 LONG + 2 NEUTRAL ⇒ ratio = 2/4 = 0.5 < 0.667 ⇒ NoAction (NEUTRALs dilute the consensus ratio).
        val votes = listOf(
            vote("a", SignalDirection.LONG, 0.9), vote("b", SignalDirection.LONG, 0.9),
            vote("c", SignalDirection.NEUTRAL, null), vote("d", SignalDirection.NEUTRAL, null),
        )
        assertNull(CandidateGate.consensusVote(votes, minConsensusRatio = 2.0 / 3.0, minAvgConfidence = 0.6))
    }

    @Test
    fun `consensusVote vetoes on low agreeing confidence even when the ratio passes`() {
        // 2 LONG (0.5) + 1 SHORT ⇒ ratio 2/3 OK, but agreeing-conf 0.5 < 0.6 ⇒ NoAction.
        val votes = listOf(vote("a", SignalDirection.LONG, 0.5), vote("b", SignalDirection.LONG, 0.5), vote("c", SignalDirection.SHORT, 0.9))
        assertNull(CandidateGate.consensusVote(votes, minConsensusRatio = 2.0 / 3.0, minAvgConfidence = 0.6))
        // raise nothing but the conf bar passing geometry: same ratio, higher agreeing-conf ⇒ trades LONG.
        val strong = listOf(vote("a", SignalDirection.LONG, 0.7), vote("b", SignalDirection.LONG, 0.7), vote("c", SignalDirection.SHORT, 0.9))
        assertEquals(SignalDirection.LONG, CandidateGate.consensusVote(strong, minConsensusRatio = 2.0 / 3.0, minAvgConfidence = 0.6))
    }

    @Test
    fun `consensusVote returns NoAction below the min-provider guard`() {
        assertNull(CandidateGate.consensusVote(listOf(vote("a", SignalDirection.LONG, 0.9)), 2.0 / 3.0, 0.6))
    }

    // ---- end-to-end: strategies + RESTRAINT/SELECTION deltas over the shared space ----

    @Test
    fun `candidate set scores every strategy over the shared space with restraint and selection deltas`() = runTest {
        val ts = 100 * hourMs
        val provider = candleProvider(ts)
        // c1: unanimous LONG @0.8 ⇒ consensus trades LONG. c2: 2 LONG @0.5 + 1 SHORT ⇒ majority LONG but
        // agreeing-conf 0.5 < 0.6 ⇒ consensus NoAction, while ALWAYS-TRADE still takes the LONG majority.
        val fixture = candidateFixture(
            point("c1", ts, hasTaken = true, "p1" to ("LONG" to 0.8), "p2" to ("LONG" to 0.8), "p3" to ("LONG" to 0.8)),
            point("c2", ts, hasTaken = false, "p1" to ("LONG" to 0.5), "p2" to ("LONG" to 0.5), "p3" to ("SHORT" to 0.5)),
        )
        val report = DecisionReplayRunner(provider).runCandidateSet(
            fixture, "consensus≈trend; restraint≈wash", noFeeConfig(), seed = 42L, horizonHours = 1,
            consensusRatioThreshold = 2.0 / 3.0, confThreshold = 0.6,
        )

        assertEquals(2, report.actionableN)
        assertEquals(0, report.excludedInsufficientProviders + report.excludedNeutralOrTied)
        assertEquals(2, report.scoreableN)
        assertEquals(1, report.actionableMatchedTaken) // only c1 has_taken

        // rLong = +2 (TP), rShort = -1 (SL) under the fee-free ATR geometry.
        val consensus = report.summaries.first { it.name == "consensus-gate" }
        val always = report.summaries.first { it.name == "always-trade" }
        val trend = report.summaries.first { it.name == "trend-only" }
        assertEquals(1, consensus.tradeN); assertEquals(1, consensus.noActionN)
        assertEquals(2.0, consensus.netR, 1e-9) // c1 LONG (+2), c2 NoAction (0)
        assertEquals(2, always.tradeN)
        assertEquals(4.0, always.netR, 1e-9)   // both LONG (+2 each)
        assertEquals(4.0, trend.netR, 1e-9)    // rising 4h slope ⇒ LONG both (+2 each)

        // RESTRAINT = consensus − always = -2 (the gate abstained on c2, which would have WON +2 ⇒ left money on table).
        assertEquals(-2.0, report.restraintDelta.totalDeltaNetR, 1e-9)
        // SELECTION = consensus − trend = -2 here (consensus abstained where trend traded a winner).
        assertEquals(-2.0, report.selectionDelta.totalDeltaNetR, 1e-9)

        // per-provider p3 votes SHORT on c2 ⇒ +2 (c1 LONG) + (-1) (c2 SHORT) = +1.
        val p3 = report.summaries.first { it.name == "provider:p3" }
        assertEquals(1.0, p3.netR, 1e-9)

        // Eval-only, always; deterministic render.
        assertFalse(report.promotionEligible)
        assertFalse(report.liveEligible)
        val md = report.render()
        assertTrue(md.contains("EVAL-ONLY"))
        assertTrue(md.contains("NEVER authorizes a live change"))
        assertTrue(md.contains("MIGRATED 0.58→0.6"), "report must carry the threshold-migration caveat")
        assertTrue(md.contains("NEAR-DEGENERATE"), "report must carry the consensus-gate degeneracy caveat")
        assertEquals(md, DecisionReplayRunner(provider).runCandidateSet(
            fixture, "consensus≈trend; restraint≈wash", noFeeConfig(), seed = 42L, horizonHours = 1,
            consensusRatioThreshold = 2.0 / 3.0, confThreshold = 0.6,
        ).render())
    }

    @Test
    fun `a point with no ATR is skipped for ALL strategies and never uses a fixed fallback`() = runTest {
        val ts = 100 * hourMs
        // No "60" (ATR) candles ⇒ atrPlanFor returns null ⇒ the point is dropped (NOT scored via fixedPlanFor).
        val provider = MapKlineProvider(
            mapOf(
                "240" to (1..20).map { fourHourCandle(ts - (21 - it) * 4 * hourMs, close = 80.0 + it) },
                "5" to fiveMinPath(ts, horizonMs = hourMs),
            ),
        )
        val fixture = candidateFixture(
            point("c1", ts, hasTaken = false, "p1" to ("LONG" to 0.8), "p2" to ("LONG" to 0.8)),
        )
        val report = DecisionReplayRunner(provider).runCandidateSet(
            fixture, "no-atr", noFeeConfig(), seed = 1L, horizonHours = 1, consensusRatioThreshold = 2.0 / 3.0, confThreshold = 0.6,
        )
        assertEquals(1, report.actionableN)
        assertEquals(0, report.scoreableN)
        assertEquals(1, report.skippedNoAtr)
        assertTrue(report.summaries.all { it.pointsN == 0 }, "no point scored ⇒ every strategy has 0 points (no fixed-plan leak)")
    }

    @Test
    fun `single-provider and tied points are excluded from the population and never traded`() = runTest {
        val ts = 100 * hourMs
        val provider = candleProvider(ts)
        val fixture = candidateFixture(
            point("solo", ts, hasTaken = false, "p1" to ("LONG" to 0.9)),                       // < 2 providers
            point("tie", ts, hasTaken = false, "p1" to ("LONG" to 0.9), "p2" to ("SHORT" to 0.9)), // tied majority
        )
        val report = DecisionReplayRunner(provider).runCandidateSet(
            fixture, "excluded", noFeeConfig(), seed = 1L, horizonHours = 1, consensusRatioThreshold = 2.0 / 3.0, confThreshold = 0.6,
        )
        assertEquals(0, report.actionableN)
        assertEquals(1, report.excludedInsufficientProviders)
        assertEquals(1, report.excludedNeutralOrTied)
        assertEquals(0, report.scoreableN)
        assertEquals(0.0, report.summaries.first { it.name == "always-trade" }.netR, 1e-9)
    }

    @Test
    fun `rejected non_actions reconcile heuristically to actionable-not-taken points`() = runTest {
        val ts = 100 * hourMs
        val far = ts + 24 * hourMs
        val provider = MapKlineProvider(emptyMap()) // no klines ⇒ points skip scoring, but reconciliation runs first
        val fixture = ReplayFixture(
            schemaVersion = 3,
            cases = emptyList(),
            nonActions = listOf(
                nonAction("na-match", "LONG", ts + 60_000L), // within 10m of c2 ⇒ matched
                nonAction("na-miss", "SHORT", far),          // no point within window ⇒ unmatched
                nonAction("na-neutral", "NEUTRAL", ts),      // non-directional ⇒ excluded from the directional set
            ),
            candidatePoints = listOf(
                point("c1", ts, hasTaken = true, "p1" to ("LONG" to 0.8), "p2" to ("LONG" to 0.8)),  // taken ⇒ not matchable
                point("c2", ts, hasTaken = false, "p1" to ("LONG" to 0.8), "p2" to ("LONG" to 0.8)), // not-taken ⇒ matchable
            ),
        )
        val report = DecisionReplayRunner(provider).runCandidateSet(
            fixture, "reconcile", noFeeConfig(), seed = 1L, horizonHours = 1, consensusRatioThreshold = 2.0 / 3.0, confThreshold = 0.6,
        )
        assertEquals(2, report.actionableN)
        assertEquals(1, report.actionableMatchedTaken)   // c1
        assertEquals(2, report.directionalNonActionsN)   // na-match + na-miss (na-neutral excluded)
        assertEquals(1, report.rejectedHeuristicMatched) // na-match ↔ c2
        assertEquals(1, report.rejectedUnmatched)        // na-miss (24h away)
        assertEquals(0, report.rejectedAmbiguous)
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

    /** Provider with rising 4h slope (⇒ trend LONG), flat 1h ATR (⇒ 2% stop), and a 5m path that hits the LONG TP. */
    private fun candleProvider(ts: Long) = MapKlineProvider(
        mapOf(
            "60" to (60 until 100).map { hourCandle(it * hourMs, close = 100.0, high = 101.0, low = 99.0) },
            "240" to (1..20).map { fourHourCandle(ts - (21 - it) * 4 * hourMs, close = 80.0 + it) },
            "5" to fiveMinPath(ts, horizonMs = hourMs),
        ),
    )

    /** First 5m candle resolves (high 106 ⇒ LONG TP 104 / SHORT SL 102); flat fillers extend past the horizon. */
    private fun fiveMinPath(ts: Long, horizonMs: Long): List<MarketEvent.CandleUpdate> = buildList {
        add(fiveMinCandle(ts, open = 100.0, high = 106.0, low = 99.5))
        var t = ts + fiveMin
        while (t <= ts + horizonMs + fiveMin) {
            add(fiveMinCandle(t, open = 100.0, high = 100.4, low = 99.6))
            t += fiveMin
        }
    }

    private fun sig(dir: String, conf: Double) = ReplayCandidateSignal(dir, conf)

    private fun provider(name: String, vararg signals: ReplayCandidateSignal) =
        ReplayCandidateProvider(provider = name, modelId = name, signals = signals.toList())

    private fun vote(name: String, dir: SignalDirection?, conf: Double?) = CandidateGate.ProviderVote(name, dir, conf)

    private fun point(
        cycleId: String,
        ts: Long,
        hasTaken: Boolean,
        vararg providers: Pair<String, Pair<String, Double>>,
    ) = ReplayCandidatePoint(
        cycleId = cycleId,
        symbol = "BTCUSDT",
        decisionTsMs = ts,
        hasTaken = hasTaken,
        providers = providers.map { (name, dc) -> provider(name, sig(dc.first, dc.second)) },
    )

    private fun nonAction(id: String, dir: String, ts: Long) = ReplayNonAction(
        nonActionId = id,
        symbol = "BTCUSDT",
        consideredDirection = dir,
        rejectionReason = "Consensus 50% below minimum 67%",
        signalConfidence = 0.5,
        entryTimeMs = ts,
        hypotheticalEntryPrice = 100.0,
    )

    private fun candidateFixture(vararg points: ReplayCandidatePoint) = ReplayFixture(
        schemaVersion = 3,
        generatedAtUtc = "2026-06-16T00:00:00Z",
        cases = emptyList(),
        candidatePoints = points.toList(),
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
