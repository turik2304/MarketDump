package com.marketdump.app

import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExecutionResult
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.NonActionRecord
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
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pins the per-cycle provider-fanout contract documented in ADR-001 §7.4:
 * for each eligible symbol, every configured provider is invoked, and
 * AI_PROVIDERS_UNAVAILABLE activates only when ALL providers fail across
 * ALL symbols (deactivates when ≥2 succeed).
 */
class AnalysisCycleWorkerTest {

    private val symbol = "BTCUSDT"

    private class CountingProvider(
        override val name: String,
        override val modelId: String,
        private val mode: Mode,
    ) : AiAnalysisProvider {
        enum class Mode { SUCCEED, THROW }
        val invocations = AtomicInteger(0)
        override suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult {
            invocations.incrementAndGet()
            if (mode == Mode.THROW) error("forced failure for $name")
            return AnalysisResult(
                analysisId = "$modelId-${Clock.System.now().toEpochMilliseconds()}",
                provider = name,
                modelId = modelId,
                timestamp = Clock.System.now(),
                marketSentiment = Sentiment.NEUTRAL,
                confidenceScore = 0.7,
                keyInsights = emptyList(),
                signals = emptyList(),
                reasoning = "test",
                riskFactors = emptyList(),
                timeHorizon = TimeHorizon.MEDIUM,
            )
        }
        override suspend fun assessRisk(decision: ProposedDecision): RiskAssessment =
            RiskAssessment(approved = true, riskScore = 0.0, level = RiskLevel.LOW)
    }

    private class FakeTradeExecutor : TradeExecutor {
        override suspend fun openPosition(decision: TradingDecision): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun closePosition(positionId: String, reason: String): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun getOpenPositions(): List<Position> = emptyList()
        override suspend fun getBalance(): PortfolioBalance =
            PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0)
    }

    private class NoActionDecisionEngine : DecisionEngine {
        override suspend fun evaluate(context: DecisionContext): DecisionEngineResult =
            DecisionEngineResult.NoAction(
                symbol = context.symbol,
                reason = "test stub",
                signalConfidence = 0.0,
            )
    }

    private class RecordingRiskManager : RiskManager {
        val activated = mutableListOf<FallbackTrigger>()
        val deactivated = mutableListOf<FallbackTrigger>()
        override suspend fun assess(
            decision: ProposedDecision,
            portfolioBalance: PortfolioBalance,
            openPositions: List<Position>,
        ): RiskAssessment = RiskAssessment(approved = true, riskScore = 0.0, level = RiskLevel.LOW)
        override suspend fun recordOutcome(outcome: DecisionOutcome) = Unit
        override suspend fun recomputeLossFallbacks() = Unit
        override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean = true
        override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) {
            activated.add(trigger)
        }
        override suspend fun deactivateFallback(trigger: FallbackTrigger) {
            deactivated.add(trigger)
        }
        override suspend fun activeFallbackStates(): List<FallbackState> = emptyList()
        override suspend fun isEligibleAsset(symbol: String): Boolean = true
        override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double = 0.0
        override suspend fun isInCooldown(symbol: String): Boolean = false
        override suspend fun setCooldown(symbol: String) = Unit
    }

    private class StaticEventsRepo(private val events: List<MarketEvent>) : MarketEventRepository {
        override suspend fun save(event: MarketEvent) = Unit
        override suspend fun saveAll(events: List<MarketEvent>) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<MarketEvent> = events
        override suspend fun findBetween(
            symbol: String,
            from: Instant,
            to: Instant,
            limit: Int,
        ): List<MarketEvent> = events.filter { it.timestamp in from..to }
    }

    private class CountingAnalysisRepo : AnalysisResultRepository {
        val saved = mutableListOf<AnalysisResult>()
        override suspend fun save(result: AnalysisResult) {
            saved.add(result)
        }
        override suspend fun findRecent(symbol: String?, limit: Int): List<AnalysisResult> = saved
        override suspend fun findByCycleId(cycleId: String): List<AnalysisResult> =
            saved.filter { it.cycleId == cycleId }
    }

    private val noopDecisionRepo = object : DecisionRepository {
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = null
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
    }

    private val noopNonActionRepo = object : NonActionRepository {
        override suspend fun save(record: NonActionRecord) = Unit
        override suspend fun findRecent(limit: Int): List<NonActionRecord> = emptyList()
        override suspend fun updateOutcome(id: String, hypotheticalOutcomePercent: Double) = Unit
    }

    private val zeroSpendAuditRepo = object : AiCallAuditRepository {
        override suspend fun save(audit: AiCallAudit) = Unit
        override suspend fun totalCostSince(since: Instant): Double = 0.0
        override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = emptyList()
    }

    private fun priceEvent() = MarketEvent.PriceUpdate(
        id = "px-1",
        timestamp = Clock.System.now(),
        source = DataSource.BYBIT,
        symbol = symbol,
        price = 100.0,
        volume24h = 1000.0,
        changePercent24h = 0.0,
    )

    private fun config() = AppConfig(
        primarySymbols = listOf(symbol),
        secondarySymbols = emptyList(),
        analysisCycleIntervalMinutes = 1,
    )

    private fun worker(
        providers: List<AiAnalysisProvider>,
        risk: RecordingRiskManager,
        events: StaticEventsRepo,
        analysis: CountingAnalysisRepo,
    ) = AnalysisCycleWorker(
        config = config(),
        providers = providers,
        decisionEngine = NoActionDecisionEngine(),
        tradeExecutor = FakeTradeExecutor(),
        riskManager = risk,
        marketEventRepo = events,
        analysisResultRepo = analysis,
        decisionRepo = noopDecisionRepo,
        nonActionRepo = noopNonActionRepo,
        aiCallAuditRepo = zeroSpendAuditRepo,
    )

    @Test
    fun `all 3 providers succeed — every provider invoked, results saved, no AI_PROVIDERS_UNAVAILABLE activation`() = runTest {
        val providers = listOf(
            CountingProvider("p1", "m1", CountingProvider.Mode.SUCCEED),
            CountingProvider("p2", "m2", CountingProvider.Mode.SUCCEED),
            CountingProvider("p3", "m3", CountingProvider.Mode.SUCCEED),
        )
        val risk = RecordingRiskManager()
        val analysis = CountingAnalysisRepo()
        worker(providers, risk, StaticEventsRepo(listOf(priceEvent())), analysis).runCycle()

        providers.forEach { assertEquals(1, it.invocations.get(), "${it.name} should be invoked once") }
        assertEquals(3, analysis.saved.size, "all 3 successful results persisted")
        assertFalse(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must NOT activate when providers succeed",
        )
        assertTrue(
            risk.deactivated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must deactivate when ≥2 providers succeed",
        )
    }

    @Test
    fun `all 3 providers throw — every provider invoked, no results saved, AI_PROVIDERS_UNAVAILABLE activates`() = runTest {
        val providers = listOf(
            CountingProvider("p1", "m1", CountingProvider.Mode.THROW),
            CountingProvider("p2", "m2", CountingProvider.Mode.THROW),
            CountingProvider("p3", "m3", CountingProvider.Mode.THROW),
        )
        val risk = RecordingRiskManager()
        val analysis = CountingAnalysisRepo()
        worker(providers, risk, StaticEventsRepo(listOf(priceEvent())), analysis).runCycle()

        providers.forEach { assertEquals(1, it.invocations.get(), "${it.name} should be invoked once even if it throws") }
        assertEquals(0, analysis.saved.size, "no results when all providers throw")
        assertTrue(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must activate when all providers fail",
        )
    }

    @Test
    fun `1 throws + 2 succeed — every provider invoked, 2 results saved, AI_PROVIDERS_UNAVAILABLE deactivates`() = runTest {
        val providers = listOf(
            CountingProvider("p1", "m1", CountingProvider.Mode.SUCCEED),
            CountingProvider("p2", "m2", CountingProvider.Mode.THROW),
            CountingProvider("p3", "m3", CountingProvider.Mode.SUCCEED),
        )
        val risk = RecordingRiskManager()
        val analysis = CountingAnalysisRepo()
        worker(providers, risk, StaticEventsRepo(listOf(priceEvent())), analysis).runCycle()

        providers.forEach { assertEquals(1, it.invocations.get(), "${it.name} should be invoked once") }
        assertEquals(2, analysis.saved.size, "only successful results persisted")
        assertFalse(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must NOT activate when ≥2 providers succeed",
        )
        assertTrue(
            risk.deactivated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must deactivate when ≥2 providers succeed",
        )
    }
}
