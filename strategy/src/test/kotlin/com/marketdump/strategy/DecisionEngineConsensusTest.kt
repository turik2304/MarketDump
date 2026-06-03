package com.marketdump.strategy

import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.TradingSignal
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pins the per-cycle consensus contract documented in ADR-001 §7.4:
 * latest-result-per-modelId dedup → one directional vote per provider →
 * ≥2 providers + ≥minConsensusRatio + ≥minAverageConfidence gates.
 *
 * Asserts result subtypes + semantic fields, never reason strings (those are
 * implementation copy, not contract).
 */
class DecisionEngineConsensusTest {

    private val symbol = "BTCUSDT"

    private val fakeDecisionRepo = object : DecisionRepository {
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = null
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = null
    }

    private val permissiveRisk = object : RiskManager {
        override suspend fun assess(
            decision: ProposedDecision,
            portfolioBalance: PortfolioBalance,
            openPositions: List<Position>,
        ): RiskAssessment = RiskAssessment(
            approved = true,
            riskScore = 0.1,
            level = RiskLevel.LOW,
            recommendedPositionSizePercent = 5.0,
        )
        override suspend fun recordOutcome(outcome: DecisionOutcome) = Unit
        override suspend fun recomputeLossFallbacks() = Unit
        override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean = true
        override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) = Unit
        override suspend fun deactivateFallback(trigger: FallbackTrigger) = Unit
        override suspend fun activeFallbackStates(): List<FallbackState> = emptyList()
        override suspend fun isEligibleAsset(symbol: String): Boolean = true
        override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double = 0.0
        override suspend fun isInCooldown(symbol: String): Boolean = false
        override suspend fun setCooldown(symbol: String) = Unit
    }

    /**
     * Fake [ModelPerformanceRepository]. Tests that override snapshots pass a map;
     * the default empty map drives the "no snapshots → unweighted path" regression.
     */
    private class FakeTrustRepo(private val snapshots: List<ModelPerformanceSnapshot> = emptyList()) : ModelPerformanceRepository {
        override suspend fun save(snapshot: ModelPerformanceSnapshot) = Unit
        override suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot> = emptyList()
        override suspend fun findLatestAll(): List<ModelPerformanceSnapshot> = snapshots
    }

    private fun engine(
        config: AppConfig = AppConfig.DEFAULT,
        trust: ModelPerformanceRepository = FakeTrustRepo(),
    ) = DecisionEngineImpl(permissiveRisk, ReversalGuard(config, fakeDecisionRepo), config, trust)

    private fun signal(direction: SignalDirection, confidence: Double) = TradingSignal(
        symbol = symbol,
        direction = direction,
        confidence = confidence,
        rationale = "test",
        timeHorizon = TimeHorizon.MEDIUM,
        signalType = "TEST",
    )

    private fun analysis(
        modelId: String,
        direction: SignalDirection,
        confidence: Double,
        at: Instant = Clock.System.now(),
    ) = AnalysisResult(
        analysisId = "$modelId-${at.toEpochMilliseconds()}",
        provider = modelId,
        modelId = modelId,
        timestamp = at,
        marketSentiment = Sentiment.NEUTRAL,
        confidenceScore = confidence,
        keyInsights = emptyList(),
        signals = listOf(signal(direction, confidence)),
        reasoning = "test",
        riskFactors = emptyList(),
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun priceEvent(price: Double = 100.0) = MarketEvent.PriceUpdate(
        id = "px-1",
        timestamp = Clock.System.now(),
        source = com.marketdump.core.model.DataSource.BYBIT,
        symbol = symbol,
        price = price,
        volume24h = 1000.0,
        changePercent24h = 0.0,
    )

    private fun context(results: List<AnalysisResult>) = DecisionContext(
        symbol = symbol,
        analysisResults = results,
        latestEvents = listOf(priceEvent()),
        portfolioBalance = PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0),
        openPositions = emptyList(),
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
    )

    @Test
    fun `2 providers both LONG above confidence emits Trade OpenLong`() = runTest {
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong, "expected OpenLong, got ${trade.decision::class.simpleName}")
    }

    @Test
    fun `2 providers split LONG SHORT emits NoAction with NEUTRAL considered direction`() = runTest {
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.SHORT, 0.7),
            )),
        )
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertEquals(SignalDirection.NEUTRAL, noAction.consideredDirection)
    }

    @Test
    fun `3 providers 2 LONG 1 SHORT meets minConsensusRatio emits Trade OpenLong`() = runTest {
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }

    @Test
    fun `4 providers 2 LONG 1 SHORT 1 NEUTRAL below minConsensusRatio emits NoAction with LONG considered`() = runTest {
        // 2/4 = 0.5 < default minConsensusRatio (0.667). Consensus direction is LONG (longVotes > shortVotes).
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
                analysis("m4", SignalDirection.NEUTRAL, 0.7),
            )),
        )
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertEquals(SignalDirection.LONG, noAction.consideredDirection)
        // Must carry the would-be entry price so AnalysisCycleWorker persists the non-action.
        assertEquals(100.0, noAction.hypotheticalEntryPrice)
    }

    @Test
    fun `1 provider only emits NoAction with no considered direction`() = runTest {
        val result = engine().evaluate(
            context(listOf(analysis("m1", SignalDirection.LONG, 0.9))),
        )
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertNull(noAction.consideredDirection, "insufficient-providers branch must not set consideredDirection")
    }

    @Test
    fun `dedup keeps latest per modelId — earlier SHORT shadowed by later LONG plus other LONG emits Trade OpenLong`() = runTest {
        val older = Instant.fromEpochMilliseconds(1_000)
        val newer = Instant.fromEpochMilliseconds(2_000)
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.SHORT, 0.7, at = older),
                analysis("m1", SignalDirection.LONG, 0.7, at = newer),
                analysis("m2", SignalDirection.LONG, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong, "dedup must keep newer SHORT->LONG vote for m1")
    }

    @Test
    fun `2 LONG below minAverageConfidence emits NoAction with LONG considered`() = runTest {
        // Both 0.5 < default minAverageConfidence (0.6). Consensus reaches ratio gate but fails confidence gate.
        val result = engine().evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.5),
                analysis("m2", SignalDirection.LONG, 0.5),
            )),
        )
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertEquals(SignalDirection.LONG, noAction.consideredDirection)
        // Confidence-rejected NoAction must still record the would-be entry so it persists to non_actions.
        assertEquals(100.0, noAction.hypotheticalEntryPrice)
    }

    // --- Phase 3a weighted-consensus regression + math (ADR-001 §11.5.2) ---

    private fun snap(modelId: String, trustWeight: Double, sampleCount: Int) = ModelPerformanceSnapshot(
        modelId = modelId,
        provider = modelId,
        hitRate = 0.55,
        averagePnlPercent = 0.5,
        measuredAt = Clock.System.now(),
        trustWeight = trustWeight,
        sampleCount = sampleCount,
    )

    @Test
    fun `regression — empty trust repo preserves unweighted behavior`() = runTest {
        // Same 3 providers 2 LONG 1 SHORT case; empty repo must still emit Trade OpenLong.
        val eng = engine(trust = FakeTrustRepo(emptyList()))
        val result = eng.evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }

    @Test
    fun `regression — all trust 1 point 0 above threshold preserves unweighted behavior`() = runTest {
        val min = AppConfig.DEFAULT.minOutcomesForSelfTeaching
        val eng = engine(trust = FakeTrustRepo(listOf(
            snap("m1", trustWeight = 1.0, sampleCount = min + 10),
            snap("m2", trustWeight = 1.0, sampleCount = min + 10),
            snap("m3", trustWeight = 1.0, sampleCount = min + 10),
        )))
        val result = eng.evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }

    @Test
    fun `frozen-policy gate — snapshots below min sample count are ignored`() = runTest {
        // Below-threshold snapshots would drag LONG votes down, but must be treated as 1.0
        // so the result matches the unweighted 2-of-3 LONG consensus.
        val eng = engine(trust = FakeTrustRepo(listOf(
            snap("m1", trustWeight = 0.7, sampleCount = 1),  // below threshold → ignored
            snap("m2", trustWeight = 0.7, sampleCount = 1),  // below threshold → ignored
        )))
        val result = eng.evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
            )),
        )
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }

    @Test
    fun `weighted consensus — two LONG at 1 point 2 vs one SHORT at 0 point 8 emits Trade OpenLong`() = runTest {
        val min = AppConfig.DEFAULT.minOutcomesForSelfTeaching
        val eng = engine(trust = FakeTrustRepo(listOf(
            snap("m1", trustWeight = 1.2, sampleCount = min + 10),
            snap("m2", trustWeight = 1.2, sampleCount = min + 10),
            snap("m3", trustWeight = 0.8, sampleCount = min + 10),
        )))
        val result = eng.evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.LONG, 0.7),
                analysis("m3", SignalDirection.SHORT, 0.7),
            )),
        )
        // weightedLong=2.4, weightedShort=0.8, total=3.2 → ratio=0.75 ≥ 2/3 → Trade LONG
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }

    @Test
    fun `neutrals in denominator — 1 LONG 1 NEUTRAL at equal trust emits NoAction`() = runTest {
        // Matches the unweighted 1-of-2 case: not enough consensus.
        val min = AppConfig.DEFAULT.minOutcomesForSelfTeaching
        val eng = engine(trust = FakeTrustRepo(listOf(
            snap("m1", trustWeight = 1.2, sampleCount = min + 10),
            snap("m2", trustWeight = 1.2, sampleCount = min + 10),
        )))
        val result = eng.evaluate(
            context(listOf(
                analysis("m1", SignalDirection.LONG, 0.7),
                analysis("m2", SignalDirection.NEUTRAL, 0.7),
            )),
        )
        // weightedLong=1.2, weightedShort=0, weightedNeutral=1.2, total=2.4 → ratio=0.5 < 2/3 → NoAction
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertEquals(SignalDirection.LONG, noAction.consideredDirection)
    }
}
