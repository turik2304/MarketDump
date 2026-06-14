package com.marketdump.app

import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.api.SignalCalibrationEntry
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.MarketRegime
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.TradingMode
import com.marketdump.core.model.TradingSignal
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Pins the Phase 3a self-calibration contract from ADR-001 §11.5:
 * - inputs/gating (cutoff + window + tradingMode + [asOf) upper bound)
 * - model trust formula bounds + per-run clamp
 * - signal calibration drift/per-run/[0,1] bounds
 * - idempotent re-run for fixed asOf
 * - shared-vote consistency with DecisionEngineImpl via ProviderVoteResolver
 * - near-flat hit-rate exclusion (HIT_RATE_FLAT_EPSILON_PCT=0.2)
 * - signal-type source: joined analyses, NOT DecisionOutcome.signalTypes
 */
class SelfCalibrationWorkerTest {

    // ---- Fakes ----

    private class FakeOutcomeRepo(private val all: List<DecisionOutcome>) : DecisionOutcomeRepository {
        override suspend fun save(outcome: DecisionOutcome) = Unit
        override suspend fun findByDecisionId(decisionId: String): DecisionOutcome? =
            all.firstOrNull { it.decisionId == decisionId }
        override suspend fun findSince(since: Instant): List<DecisionOutcome> =
            all.filter { it.closedAt >= since }
        override suspend fun findEligibleForCalibration(
            windowStart: Instant,
            windowEnd: Instant,
            cutoff: Instant?,
        ): List<DecisionOutcome> {
            val effectiveStart = if (cutoff != null && cutoff > windowStart) cutoff else windowStart
            return all
                .filter { it.closedAt >= effectiveStart && it.closedAt < windowEnd }
                .filter { it.tradingMode == TradingMode.PAPER || it.tradingMode == TradingMode.LIVE }
        }
    }

    private class FakeDecisionRepo(decisions: List<TradingDecision>) : DecisionRepository {
        private val byId = decisions.associateBy { it.id }
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = byId[id]
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = null
    }

    private class FakeAnalysisRepo(analyses: List<AnalysisResult>) : AnalysisResultRepository {
        private val byCycle = analyses.groupBy { it.cycleId.orEmpty() }
        override suspend fun save(result: AnalysisResult) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<AnalysisResult> = emptyList()
        override suspend fun findByCycleId(cycleId: String): List<AnalysisResult> =
            byCycle[cycleId].orEmpty()
    }

    /** Upsert-by-(modelId, measuredAt), matching ExposedModelPerformanceRepository semantics. */
    private class FakeModelPerfRepo(initial: List<ModelPerformanceSnapshot> = emptyList()) : ModelPerformanceRepository {
        private val rows = initial.toMutableList()
        val writes = mutableListOf<ModelPerformanceSnapshot>()
        override suspend fun save(snapshot: ModelPerformanceSnapshot) {
            writes.add(snapshot)
            rows.removeAll { it.modelId == snapshot.modelId && it.measuredAt == snapshot.measuredAt }
            rows.add(snapshot)
        }
        override suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot> =
            rows.filter { it.modelId == modelId && it.measuredAt >= since }
        override suspend fun findLatestAll(): List<ModelPerformanceSnapshot> =
            rows.groupBy { it.modelId }
                .mapValues { (_, snaps) -> snaps.maxByOrNull { it.measuredAt }!! }
                .values.toList()
        fun all(): List<ModelPerformanceSnapshot> = rows.toList()
    }

    private class FakeSignalCalibRepo(initial: List<SignalCalibrationEntry> = emptyList()) : SignalCalibrationRepository {
        private val rows = initial.associateBy { it.signalType }.toMutableMap()
        val writes = mutableListOf<SignalCalibrationEntry>()
        override suspend fun save(entry: SignalCalibrationEntry) {
            writes.add(entry)
            rows[entry.signalType] = entry
        }
        override suspend fun findBySignalType(signalType: String): SignalCalibrationEntry? = rows[signalType]
        override suspend fun findAll(): List<SignalCalibrationEntry> = rows.values.toList()
    }

    // ---- Fixtures ----

    private val asOf = Instant.parse("2026-04-19T00:00:00Z")

    private fun outcome(
        id: String,
        pnlPct: Double,
        closedAt: Instant = asOf - 1.days,
        mode: TradingMode = TradingMode.PAPER,
    ) = DecisionOutcome(
        decisionId = id,
        tradingMode = mode,
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
        entryPrice = 100.0,
        exitPrice = 100.0 * (1 + pnlPct / 100),
        pnlAbsolute = pnlPct,
        pnlPercent = pnlPct,
        duration = 1.minutes,
        maxDrawdown = 0.0,
        maxProfit = 0.0,
        exitReason = ExitReason.TAKE_PROFIT,
        marketConditions = "",
        closedAt = closedAt,
        portfolioEquityAtClose = 10_000.0,
    )

    private fun openLong(id: String, cycleId: String?, symbol: String = "BTCUSDT") = TradingDecision.OpenLong(
        id = id,
        timestamp = asOf - 2.days,
        symbol = symbol,
        rationale = "t",
        consensusScore = 0.75,
        riskScore = 0.1,
        entryPrice = 100.0,
        targetPrice = 103.0,
        stopLossPrice = 99.0,
        positionSizePercent = 5.0,
        timeHorizon = TimeHorizon.MEDIUM,
        sourceCycleId = cycleId,
    )

    private fun openShort(id: String, cycleId: String?, symbol: String = "BTCUSDT") = TradingDecision.OpenShort(
        id = id,
        timestamp = asOf - 2.days,
        symbol = symbol,
        rationale = "t",
        consensusScore = 0.75,
        riskScore = 0.1,
        entryPrice = 100.0,
        targetPrice = 97.0,
        stopLossPrice = 101.0,
        positionSizePercent = 5.0,
        timeHorizon = TimeHorizon.MEDIUM,
        sourceCycleId = cycleId,
    )

    private fun analysis(
        cycleId: String,
        modelId: String,
        direction: SignalDirection,
        symbol: String = "BTCUSDT",
        signalType: String = "TEST_SIGNAL",
    ) = AnalysisResult(
        analysisId = "$cycleId-$modelId",
        provider = modelId,
        modelId = modelId,
        timestamp = asOf - 2.days,
        marketSentiment = Sentiment.NEUTRAL,
        confidenceScore = 0.7,
        keyInsights = emptyList(),
        signals = listOf(
            TradingSignal(
                symbol = symbol,
                direction = direction,
                confidence = 0.7,
                rationale = "t",
                timeHorizon = TimeHorizon.MEDIUM,
                signalType = signalType,
            ),
        ),
        reasoning = "t",
        riskFactors = emptyList(),
        timeHorizon = TimeHorizon.MEDIUM,
        cycleId = cycleId,
    )

    private fun worker(
        outcomes: List<DecisionOutcome> = emptyList(),
        decisions: List<TradingDecision> = emptyList(),
        analyses: List<AnalysisResult> = emptyList(),
        config: AppConfig = AppConfig.DEFAULT,
        priorModelSnapshots: List<ModelPerformanceSnapshot> = emptyList(),
        priorSignalEntries: List<SignalCalibrationEntry> = emptyList(),
    ): Triple<SelfCalibrationWorker, FakeModelPerfRepo, FakeSignalCalibRepo> {
        val modelRepo = FakeModelPerfRepo(priorModelSnapshots)
        val sigRepo = FakeSignalCalibRepo(priorSignalEntries)
        val w = SelfCalibrationWorker(
            config = config,
            outcomeRepo = FakeOutcomeRepo(outcomes),
            decisionRepo = FakeDecisionRepo(decisions),
            analysisResultRepo = FakeAnalysisRepo(analyses),
            modelPerformanceRepo = modelRepo,
            signalCalibrationRepo = sigRepo,
        )
        return Triple(w, modelRepo, sigRepo)
    }

    // ---- Tests ----

    @Test
    fun `empty outcomes -- no writes`() = runTest {
        val (w, modelRepo, sigRepo) = worker()
        w.runCycleSafe(asOf)
        assertTrue(modelRepo.writes.isEmpty())
        assertTrue(sigRepo.writes.isEmpty())
    }

    @Test
    fun `calibrationDecisionsAfter excludes pre-cutoff outcomes`() = runTest {
        // 10-minute default window in config → provide outcomes in a short window
        val oldOutcome = outcome("d-old", pnlPct = 2.0, closedAt = asOf - 5.days)
        val newOutcome = outcome("d-new", pnlPct = 2.0, closedAt = asOf - 1.days)
        val cutoff = asOf - 3.days  // excludes oldOutcome
        val (w, modelRepo, _) = worker(
            outcomes = listOf(oldOutcome, newOutcome),
            decisions = listOf(openLong("d-old", "c-old"), openLong("d-new", "c-new")),
            analyses = listOf(
                analysis("c-old", "m1", SignalDirection.LONG),
                analysis("c-new", "m1", SignalDirection.LONG),
            ),
            config = AppConfig.DEFAULT.copy(calibrationDecisionsAfter = cutoff),
        )
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        // only the new outcome counted → sampleCount = 1
        assertEquals(1, snap.sampleCount)
    }

    @Test
    fun `rolling window excludes outcomes older than calibrationWindowDays`() = runTest {
        val insideWindow = outcome("d-in", pnlPct = 2.0, closedAt = asOf - 89.days)
        val outsideWindow = outcome("d-out", pnlPct = 2.0, closedAt = asOf - 91.days)
        val (w, modelRepo, _) = worker(
            outcomes = listOf(insideWindow, outsideWindow),
            decisions = listOf(openLong("d-in", "c-in"), openLong("d-out", "c-out")),
            analyses = listOf(
                analysis("c-in", "m1", SignalDirection.LONG),
                analysis("c-out", "m1", SignalDirection.LONG),
            ),
        )
        w.runCycleSafe(asOf)
        assertEquals(1, modelRepo.writes.single().sampleCount)
    }

    @Test
    fun `window upper bound asOf is exclusive`() = runTest {
        val exactlyAtAsOf = outcome("d-edge", pnlPct = 2.0, closedAt = asOf)
        val justBeforeAsOf = outcome("d-ok", pnlPct = 2.0, closedAt = asOf - 1.minutes)
        val (w, modelRepo, _) = worker(
            outcomes = listOf(exactlyAtAsOf, justBeforeAsOf),
            decisions = listOf(openLong("d-edge", "c-edge"), openLong("d-ok", "c-ok")),
            analyses = listOf(
                analysis("c-edge", "m1", SignalDirection.LONG),
                analysis("c-ok", "m1", SignalDirection.LONG),
            ),
        )
        w.runCycleSafe(asOf)
        assertEquals(1, modelRepo.writes.single().sampleCount, "closedAt == asOf must be excluded")
    }

    @Test
    fun `rerun with same asOf is byte-identical (upsert overwrites)`() = runTest {
        val o = outcome("d1", pnlPct = 2.0)
        val (w, modelRepo, _) = worker(
            outcomes = listOf(o),
            decisions = listOf(openLong("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.LONG)),
        )
        w.runCycleSafe(asOf)
        w.runCycleSafe(asOf)
        val snapshots = modelRepo.all()
        assertEquals(1, snapshots.size, "upsert must keep exactly one row per (modelId, measuredAt)")
        val firstWrite = modelRepo.writes[0]
        val secondWrite = modelRepo.writes[1]
        assertEquals(firstWrite, secondWrite, "fixed asOf must produce byte-identical snapshot")
    }

    @Test
    fun `100 percent hit rate + saturating pnl drives trust toward upper cap`() = runTest {
        // 60 directional LONG outcomes, all profitable, all correctly predicted LONG
        val outcomes = (1..60).map { outcome("d$it", pnlPct = 10.0) }
        val decisions = (1..60).map { openLong("d$it", "c$it") }
        val analyses = (1..60).map { analysis("c$it", "m1", SignalDirection.LONG) }
        val (w, modelRepo, _) = worker(outcomes, decisions, analyses)
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        val expectedCap = 1.0 + AppConfig.DEFAULT.maxCalibrationDriftPercent / 100.0
        // Should be pushed toward the per-run step from prior 1.0
        assertTrue(snap.trustWeight > 1.0, "strong positive evidence must push trust above 1.0")
        assertTrue(snap.trustWeight <= expectedCap + 1e-9, "trust must not exceed upper cap")
        assertEquals(1.0, snap.hitRate, 1e-9)
    }

    @Test
    fun `per-run clamp bounds movement from prior snapshot`() = runTest {
        // Prior snapshot at 0.85. Fresh evidence would push far above; per-run cap = 0.15.
        val prior = ModelPerformanceSnapshot(
            modelId = "m1",
            provider = "m1",
            hitRate = 0.0,
            averagePnlPercent = -5.0,
            measuredAt = asOf - 1.days,
            trustWeight = 0.85,
            sampleCount = 100,
        )
        val outcomes = (1..60).map { outcome("d$it", pnlPct = 10.0) }
        val decisions = (1..60).map { openLong("d$it", "c$it") }
        val analyses = (1..60).map { analysis("c$it", "m1", SignalDirection.LONG) }
        val (w, modelRepo, _) = worker(
            outcomes, decisions, analyses,
            priorModelSnapshots = listOf(prior),
        )
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        val delta = abs(snap.trustWeight - 0.85)
        assertTrue(
            delta <= AppConfig.DEFAULT.maxCalibrationAdjustmentPerCycle + 1e-9,
            "per-run movement $delta exceeded maxCalibrationAdjustmentPerCycle=${AppConfig.DEFAULT.maxCalibrationAdjustmentPerCycle}",
        )
    }

    @Test
    fun `signal calibration applies drift bounds + per-run bounds + 0,1 clamp`() = runTest {
        // 60 outcomes all LONG+correct for signal TEST_SIGNAL → hit rate 1.0.
        val outcomes = (1..60).map { outcome("d$it", pnlPct = 5.0) }
        val decisions = (1..60).map { openLong("d$it", "c$it") }
        val analyses = (1..60).map { analysis("c$it", "m1", SignalDirection.LONG, signalType = "TEST_SIGNAL") }
        val priorEntry = SignalCalibrationEntry(
            signalType = "TEST_SIGNAL",
            baseConfidence = 0.6,
            adjustedConfidence = 0.6,
            hitRate = 0.5,
            sampleCount = 0,
            lastUpdatedAt = asOf - 30.days,
        )
        val (w, _, sigRepo) = worker(
            outcomes, decisions, analyses,
            priorSignalEntries = listOf(priorEntry),
        )
        w.runCycleSafe(asOf)
        val written = sigRepo.writes.single()
        // Per-run clamp from prior=0.6 → at most 0.6 + 0.15 = 0.75
        assertTrue(written.adjustedConfidence <= 0.6 + AppConfig.DEFAULT.maxCalibrationAdjustmentPerCycle + 1e-9)
        // Absolute drift clamp: baseConfidence=0.6 ± 0.30 → [0.30, 0.90]
        assertTrue(written.adjustedConfidence in 0.0..1.0)
        assertTrue(written.adjustedConfidence >= 0.3 - 1e-9)
        assertTrue(written.adjustedConfidence <= 0.9 + 1e-9)
    }

    @Test
    fun `signalType without prior entry is not bootstrapped by worker`() = runTest {
        // Worker does not know default confidence, so it skips unknown signal types.
        val outcomes = (1..5).map { outcome("d$it", pnlPct = 5.0) }
        val decisions = (1..5).map { openLong("d$it", "c$it") }
        val analyses = (1..5).map { analysis("c$it", "m1", SignalDirection.LONG, signalType = "UNKNOWN") }
        val (w, _, sigRepo) = worker(outcomes, decisions, analyses, priorSignalEntries = emptyList())
        w.runCycleSafe(asOf)
        assertTrue(sigRepo.writes.isEmpty(), "unknown signalType must not be bootstrapped")
    }

    @Test
    fun `first-cycle with no prior snapshot uses baseline 1 point 0 as prior for clamp`() = runTest {
        val outcomes = (1..10).map { outcome("d$it", pnlPct = 10.0) }
        val decisions = (1..10).map { openLong("d$it", "c$it") }
        val analyses = (1..10).map { analysis("c$it", "m1", SignalDirection.LONG) }
        val (w, modelRepo, _) = worker(outcomes, decisions, analyses)
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        // sampleFactor = 10/50 = 0.2 → target close to 1.0. Per-run cap from prior=1.0 is 0.15.
        val delta = abs(snap.trustWeight - 1.0)
        assertTrue(delta <= AppConfig.DEFAULT.maxCalibrationAdjustmentPerCycle + 1e-9)
    }

    @Test
    fun `shared vote resolver -- worker sees same per-model direction as engine`() = runTest {
        // Multi-signal model: 2 LONG + 1 SHORT signals → ProviderVoteResolver picks LONG.
        // Outcome is profitable LONG → model is correct.
        val outcome = outcome("d1", pnlPct = 3.0)
        val decision = openLong("d1", "c1")
        val multiSigAnalysis = AnalysisResult(
            analysisId = "a1",
            provider = "m1",
            modelId = "m1",
            timestamp = asOf - 1.days,
            marketSentiment = Sentiment.BULLISH,
            confidenceScore = 0.7,
            keyInsights = emptyList(),
            signals = listOf(
                TradingSignal("BTCUSDT", SignalDirection.LONG, 0.7, "x", TimeHorizon.MEDIUM, "S1"),
                TradingSignal("BTCUSDT", SignalDirection.LONG, 0.7, "x", TimeHorizon.MEDIUM, "S2"),
                TradingSignal("BTCUSDT", SignalDirection.SHORT, 0.7, "x", TimeHorizon.MEDIUM, "S3"),
            ),
            reasoning = "t",
            riskFactors = emptyList(),
            timeHorizon = TimeHorizon.MEDIUM,
            cycleId = "c1",
        )
        val (w, modelRepo, _) = worker(
            outcomes = listOf(outcome),
            decisions = listOf(decision),
            analyses = listOf(multiSigAnalysis),
        )
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        assertEquals(1.0, snap.hitRate, 1e-9, "majority-LONG signals + profitable LONG outcome → correct")
    }

    @Test
    fun `near-flat outcome is excluded from hit rate but included in sampleCount and pnl`() = runTest {
        // 1 profitable LONG, 1 near-flat (pnl = 0.1% < 0.2% epsilon), 1 clearly-negative LONG
        val outcomes = listOf(
            outcome("d-win", pnlPct = 2.0),
            outcome("d-flat", pnlPct = 0.1),   // epsilon-excluded
            outcome("d-lose", pnlPct = -2.0),
        )
        val decisions = listOf(openLong("d-win", "c-win"), openLong("d-flat", "c-flat"), openLong("d-lose", "c-lose"))
        val analyses = listOf(
            analysis("c-win", "m1", SignalDirection.LONG),
            analysis("c-flat", "m1", SignalDirection.LONG),
            analysis("c-lose", "m1", SignalDirection.LONG),
        )
        val (w, modelRepo, _) = worker(outcomes, decisions, analyses)
        w.runCycleSafe(asOf)
        val snap = modelRepo.writes.single()
        assertEquals(3, snap.sampleCount, "sampleCount includes the flat outcome")
        // 1 correct (d-win) / 2 directional (d-win, d-lose) = 0.5
        assertEquals(0.5, snap.hitRate, 1e-9, "flat outcome must not contribute to hit-rate numerator or denominator")
        // averagePnlPercent: (2 + 0.1 + -2) / 3 = 0.0333
        assertEquals(0.1 / 3.0, snap.averagePnlPercent, 1e-9)
    }

    @Test
    fun `signal-type source is joined analyses, not DecisionOutcome_signalTypes`() = runTest {
        // Outcome carries misleading signalTypes; analysis has the real one.
        val o = outcome("d1", pnlPct = 2.0).copy(signalTypes = listOf("WRONG_ID_FROM_INSTANCE"))
        val priorReal = SignalCalibrationEntry(
            signalType = "REAL_SIGNAL",
            baseConfidence = 0.6,
            adjustedConfidence = 0.6,
            hitRate = 0.5,
            sampleCount = 0,
            lastUpdatedAt = asOf - 30.days,
        )
        val priorWrong = SignalCalibrationEntry(
            signalType = "WRONG_ID_FROM_INSTANCE",
            baseConfidence = 0.6,
            adjustedConfidence = 0.6,
            hitRate = 0.5,
            sampleCount = 0,
            lastUpdatedAt = asOf - 30.days,
        )
        val (w, _, sigRepo) = worker(
            outcomes = listOf(o),
            decisions = listOf(openLong("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.LONG, signalType = "REAL_SIGNAL")),
            priorSignalEntries = listOf(priorReal, priorWrong),
        )
        w.runCycleSafe(asOf)
        val touchedTypes = sigRepo.writes.map { it.signalType }.toSet()
        assertTrue(
            "REAL_SIGNAL" in touchedTypes,
            "analysis-joined signalType must be calibrated",
        )
        assertTrue(
            "WRONG_ID_FROM_INSTANCE" !in touchedTypes,
            "DecisionOutcome.signalTypes must NOT drive calibration",
        )
    }

    // ---- SHORT-direction correctness (the inversion bug regression) ----

    @Test
    fun `winning SHORT with SHORT vote is a hit -- not inverted`() = runTest {
        val (w, modelRepo, _) = worker(
            outcomes = listOf(outcome("d1", pnlPct = 2.0)),
            decisions = listOf(openShort("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.SHORT)),
        )
        w.runCycleSafe(asOf)
        assertEquals(
            1.0, modelRepo.writes.single().hitRate, 1e-9,
            "a profitable SHORT correctly called SHORT must be a HIT (was inverted before the fix)",
        )
    }

    @Test
    fun `losing SHORT with SHORT vote is a miss`() = runTest {
        val (w, modelRepo, _) = worker(
            outcomes = listOf(outcome("d1", pnlPct = -2.0)),
            decisions = listOf(openShort("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.SHORT)),
        )
        w.runCycleSafe(asOf)
        assertEquals(
            0.0, modelRepo.writes.single().hitRate, 1e-9,
            "a losing SHORT means price rose — the SHORT call was wrong",
        )
    }

    @Test
    fun `losing SHORT with LONG vote is a hit`() = runTest {
        val (w, modelRepo, _) = worker(
            outcomes = listOf(outcome("d1", pnlPct = -2.0)),
            decisions = listOf(openShort("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.LONG)),
        )
        w.runCycleSafe(asOf)
        assertEquals(
            1.0, modelRepo.writes.single().hitRate, 1e-9,
            "price rose, so the LONG call was right",
        )
    }

    @Test
    fun `winning LONG with LONG vote is a hit -- no regression`() = runTest {
        val (w, modelRepo, _) = worker(
            outcomes = listOf(outcome("d1", pnlPct = 2.0)),
            decisions = listOf(openLong("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.LONG)),
        )
        w.runCycleSafe(asOf)
        assertEquals(1.0, modelRepo.writes.single().hitRate, 1e-9)
    }

    @Test
    fun `signal calibration counts a winning SHORT signal as correct`() = runTest {
        val prior = SignalCalibrationEntry(
            signalType = "TEST_SIGNAL",
            baseConfidence = 0.6,
            adjustedConfidence = 0.6,
            hitRate = 0.5,
            sampleCount = 0,
            lastUpdatedAt = asOf - 30.days,
        )
        val (w, _, sigRepo) = worker(
            outcomes = listOf(outcome("d1", pnlPct = 3.0)),
            decisions = listOf(openShort("d1", "c1")),
            analyses = listOf(analysis("c1", "m1", SignalDirection.SHORT, signalType = "TEST_SIGNAL")),
            priorSignalEntries = listOf(prior),
        )
        w.runCycleSafe(asOf)
        val written = sigRepo.writes.single()
        assertTrue(
            written.adjustedConfidence > prior.baseConfidence,
            "a correct SHORT signal must raise, not lower, its calibrated confidence",
        )
    }

    @Test
    fun `SignalDirection opposite flips long and short and fixes neutral`() {
        assertEquals(SignalDirection.SHORT, SignalDirection.LONG.opposite())
        assertEquals(SignalDirection.LONG, SignalDirection.SHORT.opposite())
        assertEquals(SignalDirection.NEUTRAL, SignalDirection.NEUTRAL.opposite())
    }
}
