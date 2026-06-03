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
import com.marketdump.core.model.FallbackMode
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Instant

class DecisionEngineImplPositionAwareTest {

    private val emptyTrustRepo = object : ModelPerformanceRepository {
        override suspend fun save(snapshot: ModelPerformanceSnapshot) = Unit
        override suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot> = emptyList()
        override suspend fun findLatestAll(): List<ModelPerformanceSnapshot> = emptyList()
    }

    private val fakeDecisionRepo = object : DecisionRepository {
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = null
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = null
    }

    private class FakeRiskManager(
        val openAllowed: Boolean = true,
        val closeAllowed: Boolean = true,
        val approvePositions: Boolean = true,
    ) : RiskManager {
        override suspend fun assess(
            decision: ProposedDecision,
            portfolioBalance: PortfolioBalance,
            openPositions: List<Position>,
        ): RiskAssessment = RiskAssessment(
            approved = approvePositions,
            riskScore = 0.1,
            level = RiskLevel.LOW,
            recommendedPositionSizePercent = 5.0,
        )
        override suspend fun recordOutcome(outcome: DecisionOutcome) = Unit
        override suspend fun recomputeLossFallbacks() = Unit
        override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean = when (action) {
            TradeAction.OPEN -> openAllowed
            TradeAction.CLOSE -> closeAllowed
        }
        override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) = Unit
        override suspend fun deactivateFallback(trigger: FallbackTrigger) = Unit
        override suspend fun activeFallbackStates(): List<FallbackState> = listOf(
            FallbackState(
                mode = FallbackMode.TRADING_HALTED,
                trigger = FallbackTrigger.DAILY_LOSS_EXCEEDED,
                activatedAt = Clock.System.now(),
                description = "test",
            ),
        )
        override suspend fun isEligibleAsset(symbol: String): Boolean = true
        override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double = 0.0
        override suspend fun isInCooldown(symbol: String): Boolean = false
        override suspend fun setCooldown(symbol: String) = Unit
    }

    private fun analysis(symbol: String, direction: SignalDirection, confidence: Double, model: String) = AnalysisResult(
        analysisId = model + "-1",
        provider = model,
        modelId = model,
        timestamp = Clock.System.now(),
        marketSentiment = Sentiment.NEUTRAL,
        confidenceScore = confidence,
        keyInsights = emptyList(),
        signals = listOf(
            TradingSignal(
                symbol = symbol,
                direction = direction,
                confidence = confidence,
                rationale = "test",
                timeHorizon = TimeHorizon.MEDIUM,
                signalType = "TEST",
            ),
        ),
        reasoning = "test",
        riskFactors = emptyList(),
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun priceEvent(symbol: String, price: Double) = MarketEvent.PriceUpdate(
        id = "px-1",
        timestamp = Clock.System.now(),
        source = com.marketdump.core.model.DataSource.BYBIT,
        symbol = symbol,
        price = price,
        volume24h = 1000.0,
        changePercent24h = 0.0,
    )

    private fun context(
        symbol: String,
        results: List<AnalysisResult>,
        positions: List<Position> = emptyList(),
        operatingPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        events: List<MarketEvent> = listOf(priceEvent(symbol, 100.0)),
    ) = DecisionContext(
        symbol = symbol,
        analysisResults = results,
        latestEvents = events,
        portfolioBalance = PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0),
        openPositions = positions,
        autonomyPhase = operatingPhase,
    )

    private fun engineWith(
        config: AppConfig,
        risk: RiskManager,
        guard: ReversalGuard,
    ) = DecisionEngineImpl(risk, guard, config, emptyTrustRepo)

    private fun heldLong(symbol: String = "BTCUSDT") = Position(
        symbol = symbol,
        side = SignalDirection.LONG,
        size = 0.1,
        entryPrice = 100.0,
        markPrice = 100.0,
        positionId = "${symbol}_LONG",
    )

    @Test
    fun `held position + Close outcome + PAPER_SUPPORT + CLOSE allowed emits Trade`() = runTest {
        val config = AppConfig(
            reversalEnabled = true,
            reversalShadowMode = false,
            operatingPhase = OperatingPhase.PAPER_SUPPORT,
        )
        val engine = engineWith(config, FakeRiskManager(), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m2"),
            ),
            positions = listOf(heldLong()),
        )
        val result = engine.evaluate(ctx)
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.CloseLong)
    }

    @Test
    fun `held position + Close outcome + CLOSE blocked emits BlockedByFallback`() = runTest {
        val config = AppConfig(reversalEnabled = true, reversalShadowMode = false)
        val engine = engineWith(config, FakeRiskManager(closeAllowed = false), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m2"),
            ),
            positions = listOf(heldLong()),
        )
        val result = engine.evaluate(ctx)
        assertTrue(result is DecisionEngineResult.BlockedByFallback, "expected BlockedByFallback, got $result")
    }

    @Test
    fun `held position + Close outcome + SUPERVISED_LIVE emits RequiresApproval`() = runTest {
        val config = AppConfig(
            reversalEnabled = true,
            reversalShadowMode = false,
            operatingPhase = OperatingPhase.SUPERVISED_LIVE,
        )
        val engine = engineWith(config, FakeRiskManager(), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m2"),
            ),
            positions = listOf(heldLong()),
            operatingPhase = OperatingPhase.SUPERVISED_LIVE,
        )
        val result = engine.evaluate(ctx)
        val req = result as? DecisionEngineResult.RequiresApproval ?: fail("expected RequiresApproval, got $result")
        assertTrue(req.decision is TradingDecision.CloseLong)
    }

    @Test
    fun `held position + Skip (reversal disabled) returns NoAction with that reason`() = runTest {
        val config = AppConfig(reversalEnabled = false)
        val engine = engineWith(config, FakeRiskManager(), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.SHORT, 0.80, "m2"),
            ),
            positions = listOf(heldLong()),
        )
        val result = engine.evaluate(ctx)
        val noAction = result as? DecisionEngineResult.NoAction ?: fail("expected NoAction, got $result")
        assertEquals("reversal_disabled", noAction.reason)
        assertEquals(SignalDirection.SHORT, noAction.consideredDirection)
    }

    @Test
    fun `flat symbol + OPEN blocked emits BlockedByFallback at open gate`() = runTest {
        val config = AppConfig(reversalEnabled = true)
        val engine = engineWith(config, FakeRiskManager(openAllowed = false), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.LONG, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.LONG, 0.80, "m2"),
            ),
        )
        val result = engine.evaluate(ctx)
        assertTrue(result is DecisionEngineResult.BlockedByFallback, "expected BlockedByFallback, got $result")
    }

    @Test
    fun `flat symbol + OPEN allowed flows through existing entry path`() = runTest {
        val config = AppConfig(reversalEnabled = true)
        val engine = engineWith(config, FakeRiskManager(), ReversalGuard(config, fakeDecisionRepo))
        val ctx = context(
            symbol = "BTCUSDT",
            results = listOf(
                analysis("BTCUSDT", SignalDirection.LONG, 0.80, "m1"),
                analysis("BTCUSDT", SignalDirection.LONG, 0.80, "m2"),
            ),
        )
        val result = engine.evaluate(ctx)
        val trade = result as? DecisionEngineResult.Trade ?: fail("expected Trade, got $result")
        assertTrue(trade.decision is TradingDecision.OpenLong)
    }
}
