package com.marketdump.app

import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.model.AssetTier
import com.marketdump.core.model.TrackedAsset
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
import com.marketdump.core.model.MarketEventType
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pins the $10/day AI spend cap (Phase 2b): when cumulative audit cost since UTC
 * midnight ≥ [AppConfig.aiDailySpendCapUsd], the cycle short-circuits and
 * AI_PROVIDERS_UNAVAILABLE activates. Also pins the empty-providers honesty fix.
 */
class AnalysisCycleWorkerSpendCapTest {

    private val symbol = "BTCUSDT"

    private class CountingProvider : AiAnalysisProvider {
        override val name: String = "p-success"
        override val modelId: String = "m-success"
        val invocations = AtomicInteger(0)
        override suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult {
            invocations.incrementAndGet()
            return AnalysisResult(
                analysisId = "a-${Clock.System.now().toEpochMilliseconds()}",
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
            DecisionEngineResult.NoAction(symbol = context.symbol, reason = "test", signalConfidence = 0.0)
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
        override suspend fun findRecentByType(
            symbol: String,
            eventType: MarketEventType,
            limit: Int,
        ): List<MarketEvent> = events.filter { it.matchesType(eventType) }.take(limit)
        override suspend fun findBetween(
            symbol: String,
            from: Instant,
            to: Instant,
            limit: Int,
        ): List<MarketEvent> = events.filter { it.timestamp in from..to }
    }

    /** Test [KlineProvider] returning a fixed candle list for every requested interval. */
    private class FakeKlineProvider(
        private val candles: List<MarketEvent.CandleUpdate> = emptyList(),
    ) : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> = candles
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

    private class FakeAuditRepo(private val totalCost: Double) : AiCallAuditRepository {
        override suspend fun save(audit: AiCallAudit) = Unit
        override suspend fun totalCostSince(since: Instant): Double = totalCost
        override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = emptyList()
    }

    private val noopDecisionRepo = object : DecisionRepository {
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = null
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = null
    }

    private val noopNonActionRepo = object : NonActionRepository {
        override suspend fun save(record: NonActionRecord) = Unit
        override suspend fun findRecent(limit: Int): List<NonActionRecord> = emptyList()
        override suspend fun findUnscored(maturedBefore: Instant, notOlderThan: Instant, limit: Int): List<NonActionRecord> = emptyList()
        override suspend fun updateOutcome(id: String, hypotheticalOutcomePercent: Double, reviewedAt: Instant) = Unit
        override suspend fun markReviewed(id: String, reviewedAt: Instant) = Unit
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

    private val testUniverse: TradingUniverse = object : TradingUniverse {
        private val assets = listOf(TrackedAsset(symbol, "bitcoin", "BTC", AssetTier.TIER_1))
        override fun activeAssets(): List<TrackedAsset> = assets
    }

    private fun worker(
        providers: List<AiAnalysisProvider>,
        risk: RecordingRiskManager,
        events: StaticEventsRepo,
        analysis: CountingAnalysisRepo,
        auditRepo: AiCallAuditRepository,
        spendCap: Double = 10.0,
    ): AnalysisCycleWorker {
        val cfg = AppConfig(
            analysisCycleIntervalMinutes = 1,
            aiDailySpendCapUsd = spendCap,
        )
        return AnalysisCycleWorker(
            config = cfg,
            tradingUniverse = testUniverse,
            providers = providers,
            decisionEngine = NoActionDecisionEngine(),
            tradeExecutor = FakeTradeExecutor(),
            riskManager = risk,
            analysisContextBuilder = AnalysisContextBuilder(events, FakeKlineProvider(), cfg),
            analysisResultRepo = analysis,
            decisionRepo = noopDecisionRepo,
            nonActionRepo = noopNonActionRepo,
            aiCallAuditRepo = auditRepo,
        )
    }

    @Test
    fun `pre-cycle spend below cap — providers invoked, cycle runs normally`() = runTest {
        val provider = CountingProvider()
        val risk = RecordingRiskManager()
        worker(
            providers = listOf(provider),
            risk = risk,
            events = StaticEventsRepo(listOf(priceEvent())),
            analysis = CountingAnalysisRepo(),
            auditRepo = FakeAuditRepo(totalCost = 3.25),
            spendCap = 10.0,
        ).runCycle()

        assertEquals(1, provider.invocations.get(), "provider should be invoked when below cap")
        assertFalse(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must NOT activate when spend below cap",
        )
    }

    @Test
    fun `pre-cycle spend at-or-above cap — providers NOT invoked, AI_PROVIDERS_UNAVAILABLE activates`() = runTest {
        val provider = CountingProvider()
        val risk = RecordingRiskManager()
        worker(
            providers = listOf(provider),
            risk = risk,
            events = StaticEventsRepo(listOf(priceEvent())),
            analysis = CountingAnalysisRepo(),
            auditRepo = FakeAuditRepo(totalCost = 10.0),
            spendCap = 10.0,
        ).runCycle()

        assertEquals(0, provider.invocations.get(), "provider MUST NOT be invoked when spend ≥ cap")
        assertTrue(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "AI_PROVIDERS_UNAVAILABLE must activate when spend ≥ cap",
        )
    }

    private class RecordingDirectionEvalRepo : com.marketdump.core.api.DirectionEvaluationRepository {
        val saved = mutableListOf<com.marketdump.core.model.DirectionEvaluationRecord>()
        override suspend fun save(record: com.marketdump.core.model.DirectionEvaluationRecord) {
            saved.add(record)
        }
        override suspend fun findRecent(limit: Int): List<com.marketdump.core.model.DirectionEvaluationRecord> = saved
    }

    private class StubTrendSource : com.marketdump.core.api.DirectionSource {
        override val kind = com.marketdump.core.model.DirectionSourceKind.TREND
        override val requiresProviderAnalysis = false
        override suspend fun resolve(
            context: com.marketdump.core.model.DecisionContext,
        ): com.marketdump.core.api.DirectionResolution =
            com.marketdump.core.api.DirectionResolution.NoDirection(
                source = kind,
                reason = "insufficient_kline_history",
            )
    }

    @Test
    fun `capped cycle keeps the v1 telemetry footprint - EXACTLY ONE activation, no false recovery, dark lane still journals`() = runTest {
        val provider = CountingProvider()
        val risk = RecordingRiskManager()
        val darkRepo = RecordingDirectionEvalRepo()
        val cfg = AppConfig(
            analysisCycleIntervalMinutes = 1,
            aiDailySpendCapUsd = 10.0,
        )
        AnalysisCycleWorker(
            config = cfg,
            tradingUniverse = testUniverse,
            providers = listOf(provider),
            decisionEngine = NoActionDecisionEngine(),
            tradeExecutor = FakeTradeExecutor(),
            riskManager = risk,
            analysisContextBuilder = AnalysisContextBuilder(StaticEventsRepo(listOf(priceEvent())), FakeKlineProvider(), cfg),
            analysisResultRepo = CountingAnalysisRepo(),
            decisionRepo = noopDecisionRepo,
            nonActionRepo = noopNonActionRepo,
            aiCallAuditRepo = FakeAuditRepo(totalCost = 10.0),
            trendEvaluationSource = StubTrendSource(),
            directionEvaluationRepo = darkRepo,
        ).runCycle()

        assertEquals(0, provider.invocations.get(), "providers must not run on a capped cycle")
        // The pre-push review P2: the recovery branch used to re-activate (duplicate FALLBACK_ACTIVATED)
        // and log a FALSE "All providers failed" ERROR every capped cycle. Restored v1 footprint =
        // exactly ONE activation, from the cap-detection path only.
        assertEquals(
            1,
            risk.activated.count { it == FallbackTrigger.AI_PROVIDERS_UNAVAILABLE },
            "capped cycle must activate the fallback EXACTLY ONCE (no recovery-branch duplicate)",
        )
        // The dark Gate-B lane must still journal on capped cycles (spend gates the PROVIDER path only).
        assertEquals(1, darkRepo.saved.size, "dark lane must journal on a capped cycle")
        assertTrue(darkRepo.saved.single().dark, "the journaled row must be the dark lane")
    }

    @Test
    fun `cap ZERO with zero spend - the Loop 38 flat-park switch blocks providers from cycle 1, dark lane journals`() = runTest {
        // The operational park setting: MARKETDUMP_AI_DAILY_SPEND_CAP_USD=0 with NOTHING spent yet.
        // `0 >= 0` must block the provider path on the very first cycle (not only after spend
        // accrues), with the exact v1 capped-cycle footprint and the dark lane unaffected.
        val provider = CountingProvider()
        val risk = RecordingRiskManager()
        val darkRepo = RecordingDirectionEvalRepo()
        val cfg = AppConfig(
            analysisCycleIntervalMinutes = 1,
            aiDailySpendCapUsd = 0.0,
        )
        AnalysisCycleWorker(
            config = cfg,
            tradingUniverse = testUniverse,
            providers = listOf(provider),
            decisionEngine = NoActionDecisionEngine(),
            tradeExecutor = FakeTradeExecutor(),
            riskManager = risk,
            analysisContextBuilder = AnalysisContextBuilder(StaticEventsRepo(listOf(priceEvent())), FakeKlineProvider(), cfg),
            analysisResultRepo = CountingAnalysisRepo(),
            decisionRepo = noopDecisionRepo,
            nonActionRepo = noopNonActionRepo,
            aiCallAuditRepo = FakeAuditRepo(totalCost = 0.0),
            trendEvaluationSource = StubTrendSource(),
            directionEvaluationRepo = darkRepo,
        ).runCycle()

        assertEquals(0, provider.invocations.get(), "cap=0 must block providers on the FIRST cycle")
        assertEquals(
            1,
            risk.activated.count { it == FallbackTrigger.AI_PROVIDERS_UNAVAILABLE },
            "cap=0 cycle must activate the fallback EXACTLY ONCE (no recovery-branch duplicate)",
        )
        assertEquals(0, risk.deactivated.count { it == FallbackTrigger.AI_PROVIDERS_UNAVAILABLE }, "no false recovery")
        assertEquals(1, darkRepo.saved.size, "dark lane must journal under cap=0 (the park's whole point)")
        assertTrue(darkRepo.saved.single().dark, "the journaled row must be the dark lane")
    }

    @Test
    fun `empty providers list at startup — start() activates AI_PROVIDERS_UNAVAILABLE`() = runTest {
        val risk = RecordingRiskManager()
        val w = worker(
            providers = emptyList(),
            risk = risk,
            events = StaticEventsRepo(emptyList()),
            analysis = CountingAnalysisRepo(),
            auditRepo = FakeAuditRepo(totalCost = 0.0),
        )
        w.start()
        // start() launches activateFallback on scope.launch; yield to let it run.
        delay(50)
        w.stop()
        assertTrue(
            risk.activated.contains(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "empty providers list must activate AI_PROVIDERS_UNAVAILABLE",
        )
    }
}
