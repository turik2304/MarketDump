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
import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.config.AppConfig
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
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.app.logging.RecentEventRingBuffer
import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

    private fun config() = AppConfig(analysisCycleIntervalMinutes = 1)

    private val testUniverse: TradingUniverse = object : TradingUniverse {
        private val assets = listOf(TrackedAsset(symbol, "bitcoin", "BTC", AssetTier.TIER_1))
        override fun activeAssets(): List<TrackedAsset> = assets
    }

    private fun worker(
        providers: List<AiAnalysisProvider>,
        risk: RecordingRiskManager,
        events: StaticEventsRepo,
        analysis: CountingAnalysisRepo,
    ) = AnalysisCycleWorker(
        config = config(),
        tradingUniverse = testUniverse,
        providers = providers,
        decisionEngine = NoActionDecisionEngine(),
        tradeExecutor = FakeTradeExecutor(),
        riskManager = risk,
        analysisContextBuilder = AnalysisContextBuilder(events, FakeKlineProvider(), config()),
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
        assertTrue(analysis.saved.all { it.symbol == symbol }, "worker stamps the analyzed symbol on every persisted result")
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

    // --- Phase 3c-telemetry regression tests (codex Bug 1 + Bug 2) ---

    private class CapturingTelemetryRepo : TelemetryEventRepository {
        val saved = CopyOnWriteArrayList<TelemetryEvent>()
        override suspend fun save(event: TelemetryEvent) {
            saved += event
        }
        override suspend fun findRecent(
            since: Instant,
            severity: Severity?,
            worker: String?,
            eventType: String?,
            limit: Int,
        ): List<TelemetryEvent> = emptyList()
        override suspend fun deleteOlderThan(cutoff: Instant, severityAtMost: Severity?): Int = 0
    }

    private class MdcCapturingProvider(
        override val name: String,
        override val modelId: String,
        private val captureCycleId: AtomicReference<String?>,
        private val captureSymbol: AtomicReference<String?>,
    ) : AiAnalysisProvider {
        override suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult {
            captureCycleId.set(MDC.get("cycleId"))
            captureSymbol.set(MDC.get("symbol"))
            return AnalysisResult(
                analysisId = "$modelId-${Clock.System.now().toEpochMilliseconds()}",
                provider = name,
                modelId = modelId,
                timestamp = Clock.System.now(),
                marketSentiment = Sentiment.NEUTRAL,
                confidenceScore = 0.6,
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

    private class ZeroEquityExecutor : TradeExecutor {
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
            PortfolioBalance(totalEquityUsd = 0.0, availableBalanceUsd = 0.0)
    }

    /** A FAILED open-positions read: getOpenPositionsOrNull() returns null (not empty); getOpenPositions() then throws. */
    private class FailingPositionsExecutor : TradeExecutor {
        override suspend fun openPosition(decision: TradingDecision): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun closePosition(positionId: String, reason: String): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun getOpenPositions(): List<Position> =
            getOpenPositionsOrNull() ?: error("open-positions read failed (test)")
        override suspend fun getOpenPositionsOrNull(): List<Position>? = null
        override suspend fun getBalance(): PortfolioBalance =
            PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0)
    }

    @Test
    fun `Bug 2 fix - cycleId MDC propagates into provider fanout via coroutineScope + MDCContext`() = runTest {
        val captureCycleId = AtomicReference<String?>(null)
        val captureSymbol = AtomicReference<String?>(null)
        val provider = MdcCapturingProvider("p1", "m1", captureCycleId, captureSymbol)

        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("test-telemetry"))
        try {
            val telemetry = TelemetryEventLogger(
                repo = CapturingTelemetryRepo(),
                telemetryScope = telemetryScope,
                recentBuffer = RecentEventRingBuffer(),
                module = "test",
            )
            val risk = RecordingRiskManager()
            val analysis = CountingAnalysisRepo()
            val worker = AnalysisCycleWorker(
                config = config(),
                tradingUniverse = testUniverse,
                providers = listOf(provider),
                decisionEngine = NoActionDecisionEngine(),
                tradeExecutor = FakeTradeExecutor(),
                riskManager = risk,
                analysisContextBuilder = AnalysisContextBuilder(StaticEventsRepo(listOf(priceEvent())), FakeKlineProvider(), config()),
                analysisResultRepo = analysis,
                decisionRepo = noopDecisionRepo,
                nonActionRepo = noopNonActionRepo,
                aiCallAuditRepo = zeroSpendAuditRepo,
                telemetry = telemetry,
            )
            worker.runCycle()

            // Before the Bug 2 fix, provider was invoked from scope.async on the
            // long-lived worker scope — MDC was empty in the provider call. The fix
            // uses coroutineScope + async(MDCContext()), which captures the calling
            // coroutine's MDC at construction time.
            assertNotNull(captureCycleId.get(), "cycleId MDC must propagate into provider fanout")
            assertEquals(symbol, captureSymbol.get(), "symbol MDC must propagate into provider fanout")
        } finally {
            telemetryScope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun `Bug 1 fix - zero-equity cycle emits CYCLE_SKIPPED_ZERO_EQUITY with cycleId in MDC`() = runTest {
        val capturingRepo = CapturingTelemetryRepo()
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("test-telemetry"))
        try {
            val telemetry = TelemetryEventLogger(
                repo = capturingRepo,
                telemetryScope = telemetryScope,
                recentBuffer = RecentEventRingBuffer(),
                module = "test",
            )
            val worker = AnalysisCycleWorker(
                config = config(),
                tradingUniverse = testUniverse,
                providers = listOf(
                    CountingProvider("p1", "m1", CountingProvider.Mode.SUCCEED),
                ),
                decisionEngine = NoActionDecisionEngine(),
                tradeExecutor = ZeroEquityExecutor(),   // forces zero-equity skip
                riskManager = RecordingRiskManager(),
                analysisContextBuilder = AnalysisContextBuilder(StaticEventsRepo(emptyList()), FakeKlineProvider(), config()),
                analysisResultRepo = CountingAnalysisRepo(),
                decisionRepo = noopDecisionRepo,
                nonActionRepo = noopNonActionRepo,
                aiCallAuditRepo = zeroSpendAuditRepo,
                telemetry = telemetry,
            )
            worker.runCycle()
            // Wait for fire-and-forget DB writes to land.
            val deadline = System.currentTimeMillis() + 1000
            while (System.currentTimeMillis() < deadline) {
                if (capturingRepo.saved.any { it.eventType == EventType.CYCLE_SKIPPED_ZERO_EQUITY }) break
                Thread.sleep(20)
            }

            val skipEvent = capturingRepo.saved.firstOrNull { it.eventType == EventType.CYCLE_SKIPPED_ZERO_EQUITY }
            assertNotNull(skipEvent, "CYCLE_SKIPPED_ZERO_EQUITY must be emitted on zero-equity short-circuit")
            // Before the Bug 1 fix, cycleId was generated AFTER the balance check, so
            // skipped-cycle telemetry was untraceable. The fix moves cycleId to the
            // first line of runCycle() so even skips carry the correlation key.
            assertNotNull(skipEvent!!.cycleId, "skipped-cycle telemetry must carry cycleId (Bug 1 regression)")
        } finally {
            telemetryScope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun `positions read unavailable - cycle skips fail-closed, no provider invoked, emits CYCLE_SKIPPED_POSITIONS_UNAVAILABLE`() = runTest {
        val capturingRepo = CapturingTelemetryRepo()
        val provider = CountingProvider("p1", "m1", CountingProvider.Mode.SUCCEED)
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("test-telemetry"))
        try {
            val telemetry = TelemetryEventLogger(
                repo = capturingRepo,
                telemetryScope = telemetryScope,
                recentBuffer = RecentEventRingBuffer(),
                module = "test",
            )
            val worker = AnalysisCycleWorker(
                config = config(),
                tradingUniverse = testUniverse,
                providers = listOf(provider),
                decisionEngine = NoActionDecisionEngine(),
                tradeExecutor = FailingPositionsExecutor(),   // open-positions read FAILS (returns null)
                riskManager = RecordingRiskManager(),
                analysisContextBuilder = AnalysisContextBuilder(StaticEventsRepo(listOf(priceEvent())), FakeKlineProvider(), config()),
                analysisResultRepo = CountingAnalysisRepo(),
                decisionRepo = noopDecisionRepo,
                nonActionRepo = noopNonActionRepo,
                aiCallAuditRepo = zeroSpendAuditRepo,
                telemetry = telemetry,
            )
            worker.runCycle()

            // Fail-closed: a failed positions read must NOT be treated as a flat account → zero AI calls,
            // zero decisioning, zero orders (no symbol loop is entered at all).
            assertEquals(0, provider.invocations.get(), "no provider may be invoked when the open-positions read failed")

            val deadline = System.currentTimeMillis() + 1000
            while (System.currentTimeMillis() < deadline) {
                if (capturingRepo.saved.any { it.eventType == EventType.CYCLE_SKIPPED_POSITIONS_UNAVAILABLE }) break
                Thread.sleep(20)
            }
            val skipEvent = capturingRepo.saved.firstOrNull { it.eventType == EventType.CYCLE_SKIPPED_POSITIONS_UNAVAILABLE }
            assertNotNull(skipEvent, "CYCLE_SKIPPED_POSITIONS_UNAVAILABLE must be emitted when the open-positions read fails")
        } finally {
            telemetryScope.coroutineContext[Job]?.cancel()
        }
    }
}
