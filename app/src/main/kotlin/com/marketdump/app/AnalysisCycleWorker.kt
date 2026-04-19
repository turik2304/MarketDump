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
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.TradingDecision
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTime
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime

private val logger = KotlinLogging.logger {}

/**
 * Timer-based orchestrator that closes the analysis loop (ADR-001 §7.4, §8).
 *
 * Each cycle: recent events → AI providers → consensus decision → trade execution.
 * First cycle runs immediately on start, then repeats at [AppConfig.analysisCycleIntervalMinutes].
 */
internal class AnalysisCycleWorker(
    private val config: AppConfig,
    private val providers: List<AiAnalysisProvider>,
    private val decisionEngine: DecisionEngine,
    private val tradeExecutor: TradeExecutor,
    private val riskManager: RiskManager,
    private val marketEventRepo: MarketEventRepository,
    private val analysisResultRepo: AnalysisResultRepository,
    private val decisionRepo: DecisionRepository,
    private val nonActionRepo: NonActionRepository,
    private val aiCallAuditRepo: AiCallAuditRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val runtimeSnapshot: RuntimeSnapshot? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    fun start() {
        if (!config.analysisEnabled) {
            logger.info { "Analysis cycle worker disabled (analysisEnabled=false)" }
            return
        }
        if (providers.isEmpty()) {
            logger.error { "No AI analysis providers configured — activating AI_PROVIDERS_UNAVAILABLE; analysis cycle will not start" }
            scope.launch { riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE) }
            return
        }

        val intervalMinutes = config.analysisCycleIntervalMinutes
        logger.info { "Analysis cycle worker started (interval: ${intervalMinutes}min, providers: ${providers.map { it.name }})" }

        scope.launch {
            while (isActive) {
                cycleMutex.withLock {
                    runCycleSafe()
                }
                delay(intervalMinutes.minutes)
            }
        }
    }

    fun stop() {
        scope.cancel()
        logger.info { "Analysis cycle worker stopped" }
    }

    private suspend fun runCycleSafe() {
        heartbeat?.recordAttempt(HealthWorkerNames.ANALYSIS_CYCLE)
        try {
            runCycle()
            heartbeat?.recordSuccess(HealthWorkerNames.ANALYSIS_CYCLE)
        } catch (e: Exception) {
            heartbeat?.recordFailure(HealthWorkerNames.ANALYSIS_CYCLE, e)
            logger.error(e) { "Analysis cycle failed" }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    internal suspend fun runCycle() {
        val cycleDuration = measureTime {
            val balance = tradeExecutor.getBalance()
            runtimeSnapshot?.updatePortfolio(balance, Clock.System.now())
            if (balance.totalEquityUsd <= 0) {
                logger.error { "Skipping cycle — portfolio equity is zero (balance unavailable or empty)" }
                return
            }

            val utcMidnight = Clock.System.now().toLocalDateTime(TimeZone.UTC).date
                .atStartOfDayIn(TimeZone.UTC)
            val dailySpendUsd = aiCallAuditRepo.totalCostSince(utcMidnight)
            if (dailySpendUsd >= config.aiDailySpendCapUsd) {
                logger.error {
                    "Daily AI spend cap exceeded ($%.2f ≥ $%.2f USD) — activating AI_PROVIDERS_UNAVAILABLE until UTC midnight"
                        .format(dailySpendUsd, config.aiDailySpendCapUsd)
                }
                riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
                return
            }

            val openPositions = tradeExecutor.getOpenPositions()
            val fallbacks = riskManager.activeFallbackStates()
            val symbols = config.primarySymbols + config.secondarySymbols
            val cycleId = Uuid.random().toString()
            var totalProviderSuccesses = 0

            for (symbol in symbols) {
                // Cooldown is an execution gate, not an analysis gate: symbols with
                // an open position still get analyzed so reversal evidence is captured
                // (DecisionEngineImpl returns NoAction for them anyway).
                val hasOpenPosition = openPositions.any { it.symbol == symbol }
                if (!hasOpenPosition && riskManager.isInCooldown(symbol)) {
                    logger.debug { "Skipping $symbol — in cooldown (flat symbol)" }
                    continue
                }

                // Position-stacking guard moved into DecisionEngineImpl (Phase 1a):
                // analyze even when a position is open so reversal/regime-shift
                // signals are captured in analysis_results and non_actions for
                // future PositionManager (ADR-003 §11.2, Phase 1b).
                val events = marketEventRepo.findRecent(symbol, limit = 200)
                if (events.isEmpty()) {
                    logger.debug { "Skipping $symbol — no recent events" }
                    continue
                }

                val (results, successes) = analyzeSymbol(symbol, events, openPositions, balance, fallbacks, cycleId)
                totalProviderSuccesses += successes

                if (results.isEmpty()) continue

                val decisionContext = DecisionContext(
                    symbol = symbol,
                    analysisResults = results,
                    latestEvents = events,
                    portfolioBalance = balance,
                    openPositions = openPositions,
                    autonomyPhase = config.operatingPhase,
                    activeFallbacks = fallbacks,
                    cycleId = cycleId,
                )

                val outcome = decisionEngine.evaluate(decisionContext)
                handleDecisionResult(outcome, symbol)
            }

            // Fallback recovery: deactivate AI_PROVIDERS_UNAVAILABLE if providers succeeded
            if (totalProviderSuccesses >= 2) {
                riskManager.deactivateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
            } else if (totalProviderSuccesses == 0) {
                logger.error { "All providers failed for all symbols — activating AI_PROVIDERS_UNAVAILABLE fallback" }
                riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
            }
        }
        logger.info { "Analysis cycle completed in $cycleDuration" }
    }

    private suspend fun analyzeSymbol(
        symbol: String,
        events: List<com.marketdump.core.model.MarketEvent>,
        openPositions: List<Position>,
        balance: PortfolioBalance,
        fallbacks: List<com.marketdump.core.model.FallbackState>,
        cycleId: String,
    ): Pair<List<AnalysisResult>, Int> {
        val context = AnalysisContext(
            symbol = symbol,
            timestamp = Clock.System.now(),
            recentEvents = events,
            openPositions = openPositions,
            portfolioBalance = balance,
            autonomyPhase = config.operatingPhase,
            activeFallbacks = fallbacks,
            cycleId = cycleId,
        )

        val rawResults = scope.async { providers.map { provider -> scope.async { runProvider(provider, context) } }.awaitAll() }
            .await()
            .filterNotNull()
        // Stamp the worker's cycleId onto every result so Phase 3a calibration can
        // join decision_outcomes → decisions.source_cycle_id → analysis_results.cycle_id.
        // Providers don't need to know about cycles.
        val results = rawResults.map { it.copy(cycleId = cycleId) }

        // Persist each result
        for (result in results) {
            try {
                analysisResultRepo.save(result)
            } catch (e: Exception) {
                logger.warn(e) { "Failed to persist analysis result from ${result.provider}" }
            }
        }

        logger.info { "Analyzed $symbol: ${results.size}/${providers.size} providers succeeded" }
        return results to results.size
    }

    private suspend fun runProvider(provider: AiAnalysisProvider, context: AnalysisContext): AnalysisResult? {
        return try {
            val result: AnalysisResult
            val duration = measureTime { result = provider.analyzeMarketData(context) }
            logger.debug { "Provider ${provider.name} analyzed ${context.symbol} in $duration" }
            result
        } catch (e: Exception) {
            logger.warn(e) { "Provider ${provider.name} failed for ${context.symbol}" }
            null
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun handleDecisionResult(result: DecisionEngineResult, symbol: String) {
        when (result) {
            is DecisionEngineResult.Trade -> {
                val decision = result.decision
                // Save decision FIRST for audit trail
                try {
                    decisionRepo.save(decision)
                } catch (e: Exception) {
                    logger.error(e) { "Failed to persist decision for $symbol — aborting execution" }
                    return
                }
                // Then execute
                try {
                    val execResult = tradeExecutor.openPosition(decision)
                    val msg = execResult.message.orEmpty()
                    when {
                        execResult.status == ExecutionStatus.REJECTED && msg.startsWith("late_close") -> {
                            logger.info { "late_close $symbol: position already closed by exchange (decision ${decision.id} saved)" }
                        }
                        execResult.status == ExecutionStatus.ACCEPTED || execResult.status == ExecutionStatus.FILLED -> {
                            logger.info { "Executed ${decisionDirection(decision)} $symbol: ${execResult.status} (order: ${execResult.orderId})" }
                        }
                        else -> {
                            logger.warn { "Execution unexpected for $symbol: ${execResult.status} $msg" }
                            // Failed Open never created a position; flip isOpen now so the outcome
                            // reconciler doesn't wait `outcomeOrphanHours` before writing UNKNOWN.
                            if (decision is TradingDecision.OpenLong || decision is TradingDecision.OpenShort) {
                                runCatching { decisionRepo.markClosed(decision.id) }
                            }
                        }
                    }
                } catch (e: Exception) {
                    logger.error(e) { "Trade execution failed for $symbol (decision ${decision.id} saved)" }
                    if (decision is TradingDecision.OpenLong || decision is TradingDecision.OpenShort) {
                        runCatching { decisionRepo.markClosed(decision.id) }
                    }
                }
                // Set cooldown regardless of execution outcome
                riskManager.setCooldown(symbol)
            }

            is DecisionEngineResult.NoAction -> {
                logger.info { "NoAction for $symbol: ${result.reason}" }
                val direction = result.consideredDirection
                val entryPrice = result.hypotheticalEntryPrice
                if (direction != null && entryPrice != null) {
                    try {
                        nonActionRepo.save(
                            NonActionRecord(
                                id = Uuid.random().toString(),
                                timestamp = Clock.System.now(),
                                symbol = symbol,
                                consideredDirection = direction,
                                rejectionReason = result.reason,
                                signalConfidence = result.signalConfidence,
                                hypotheticalEntryPrice = entryPrice,
                            ),
                        )
                    } catch (e: Exception) {
                        logger.warn(e) { "Failed to persist non-action record for $symbol" }
                    }
                }
            }

            is DecisionEngineResult.RequiresApproval -> {
                logger.warn { "Decision for $symbol requires manual approval: ${result.reason}" }
                try {
                    decisionRepo.save(result.decision)
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to persist approval-pending decision for $symbol" }
                }
            }

            is DecisionEngineResult.BlockedByFallback -> {
                logger.info { "Decision for $symbol blocked by fallback: ${result.trigger}" }
            }
        }
    }

    private fun decisionDirection(decision: TradingDecision): String = when (decision) {
        is TradingDecision.OpenLong -> "LONG"
        is TradingDecision.OpenShort -> "SHORT"
        is TradingDecision.CloseLong -> "CLOSE_LONG"
        is TradingDecision.CloseShort -> "CLOSE_SHORT"
        is TradingDecision.Hold -> "HOLD"
    }
}
