package com.marketdump.strategy

import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pins the v2 single-resolve pass-through (Codex round-4 P1): a matching
 * [DecisionContext.preResolvedDirection] must be used VERBATIM by the engine (the source is
 * never re-resolved — journal measurement can't change the trade it measures), while a
 * source-kind MISMATCH is ignored defensively (the engine resolves its own source).
 */
class DecisionEnginePreResolvedTest {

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

    private val emptyTrustRepo = object : ModelPerformanceRepository {
        override suspend fun save(snapshot: ModelPerformanceSnapshot) = Unit
        override suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot> = emptyList()
        override suspend fun findLatestAll(): List<ModelPerformanceSnapshot> = emptyList()
    }

    /** Counting stub: records resolve() calls and returns a fixed NoDirection. */
    private class CountingSource(override val kind: DirectionSourceKind) : DirectionSource {
        override val requiresProviderAnalysis: Boolean = false
        var resolveCalls: Int = 0

        override suspend fun resolve(context: DecisionContext): DirectionResolution {
            resolveCalls++
            return DirectionResolution.NoDirection(source = kind, reason = "stub_resolved")
        }
    }

    private fun trendDirectional(direction: SignalDirection = SignalDirection.LONG) = DirectionResolution.Directional(
        source = DirectionSourceKind.TREND,
        direction = direction,
        score = 0.05,
        consensusRatio = null,
        reversalEligible = true,
        rationale = "test pre-resolved",
        ruleIds = listOf("TREND_4H_SLOPE"),
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun context(preResolved: DirectionResolution?) = DecisionContext(
        symbol = symbol,
        analysisResults = emptyList(),
        latestEvents = listOf(
            MarketEvent.PriceUpdate(
                id = "px-1",
                timestamp = Clock.System.now(),
                source = DataSource.BYBIT,
                symbol = symbol,
                price = 63000.0,
                volume24h = 1000.0,
                changePercent24h = 0.0,
            ),
        ),
        portfolioBalance = PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0),
        openPositions = emptyList(),
        preResolvedDirection = preResolved,
    )

    private fun engine(source: DirectionSource): DecisionEngineImpl {
        val config = AppConfig.DEFAULT
        return DecisionEngineImpl(
            permissiveRisk,
            ReversalGuard(config, fakeDecisionRepo),
            config,
            emptyTrustRepo,
            AtrExitPlanner(config),
            source,
        )
    }

    @Test
    fun `matching pre-resolved direction is used verbatim — the source is never re-resolved`() = runTest {
        val source = CountingSource(DirectionSourceKind.TREND)
        val result = engine(source).evaluate(context(preResolved = trendDirectional()))

        assertEquals(0, source.resolveCalls, "engine must not re-resolve when a matching pre-resolve is supplied")
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        val decision = trade.decision as? TradingDecision.OpenLong ?: fail("expected OpenLong")
        assertEquals(DirectionSourceKind.TREND, decision.directionSource)
        assertEquals(null, decision.consensusScore, "trend decisions must not fabricate a consensus")
    }

    @Test
    fun `source-kind mismatch is ignored defensively — the engine resolves its own source`() = runTest {
        // Engine is configured COMMITTEE; a TREND pre-resolve must NOT be trusted.
        val source = CountingSource(DirectionSourceKind.COMMITTEE)
        val result = engine(source).evaluate(context(preResolved = trendDirectional()))

        assertEquals(1, source.resolveCalls, "mismatched pre-resolve must fall back to the engine's own source")
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction from the stub, got $result")
        assertTrue(noAction.reason == "stub_resolved")
    }
}
