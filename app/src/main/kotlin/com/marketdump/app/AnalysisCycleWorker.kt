package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.DirectionEvaluationRepository
import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.logging.LoggingContext
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionEvaluationRecord
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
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
 *
 * Phase 3c-telemetry: cycle now wraps in [LoggingContext.withContext] so MDC keys
 * (`cycleId`, `worker`, `symbol`, `provider`, `decisionId`) propagate across the
 * provider fanout into every log line and [TelemetryEventLogger] call.
 */
internal class AnalysisCycleWorker(
    private val config: AppConfig,
    private val tradingUniverse: TradingUniverse,
    private val providers: List<AiAnalysisProvider>,
    private val decisionEngine: DecisionEngine,
    private val tradeExecutor: TradeExecutor,
    private val riskManager: RiskManager,
    private val analysisContextBuilder: AnalysisContextBuilder,
    private val analysisResultRepo: AnalysisResultRepository,
    private val decisionRepo: DecisionRepository,
    private val nonActionRepo: NonActionRepository,
    private val aiCallAuditRepo: AiCallAuditRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val runtimeSnapshot: RuntimeSnapshot? = null,
    private val telemetry: TelemetryEventLogger? = null,
    // v2 (all defaulted → absent means exact v1 behavior): the TRADING direction source (read
    // for requiresProviderAnalysis/kind — its resolve() runs inside DecisionEngine), the DARK
    // trend-evaluation lane, and the evaluation journal both lanes write to.
    private val directionSource: DirectionSource? = null,
    private val trendEvaluationSource: DirectionSource? = null,
    private val directionEvaluationRepo: DirectionEvaluationRepository? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    /** v1-compatible default: absent source ⇒ the committee path, which needs providers. */
    private val providerAnalysisRequired: Boolean
        get() = directionSource?.requiresProviderAnalysis ?: true

    private val tradingSourceKind: DirectionSourceKind
        get() = directionSource?.kind ?: DirectionSourceKind.COMMITTEE

    fun start() {
        if (!config.analysisEnabled) {
            logger.info { "Analysis cycle worker disabled (analysisEnabled=false)" }
            return
        }
        // The provider-empty abort only applies when the trading source consumes AI analysis:
        // a provider-free source (TREND) must start with zero providers configured.
        if (providerAnalysisRequired && providers.isEmpty()) {
            logger.error { "No AI analysis providers configured — activating AI_PROVIDERS_UNAVAILABLE; analysis cycle will not start" }
            scope.launch { riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE) }
            return
        }

        val intervalMinutes = config.analysisCycleIntervalMinutes
        if (providerAnalysisRequired) {
            logger.info { "Analysis cycle worker started (interval: ${intervalMinutes}min, providers: ${providers.map { it.name }})" }
        } else {
            logger.info {
                "Analysis cycle worker started (interval: ${intervalMinutes}min, directionSource=$tradingSourceKind — " +
                    "AI providers are OFF the trade path)"
            }
        }

        // Loop 20: supervised boundary — the loop can no longer die silently inside warm-up/delay.
        launchMonitoredJob(scope, HealthWorkerNames.ANALYSIS_CYCLE, heartbeat, telemetry) {
            // Warm-up: let the WS market-data feed accumulate before the first cycle so it
            // doesn't run data-starved at cold start (see AppConfig.analysisStartupWarmupMinutes).
            val warmup = config.analysisStartupWarmupMinutes
            if (warmup > 0) {
                logger.info { "Warming up market-data feed for ${warmup}min before first analysis cycle" }
                delay(warmup.minutes)
            }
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
        runSuspendCatching { runCycle() }
            .onSuccess { heartbeat?.recordSuccess(HealthWorkerNames.ANALYSIS_CYCLE) }
            .onFailure { e ->
                heartbeat?.recordFailure(HealthWorkerNames.ANALYSIS_CYCLE, e)
                logger.error(e) { "Analysis cycle failed" }
            }
    }

    @OptIn(ExperimentalUuidApi::class)
    internal suspend fun runCycle() {
        // Bug 1 fix: generate cycleId FIRST so skipped cycles (zero equity, spend-cap)
        // still carry a correlation ID into telemetry. Previously generated mid-cycle
        // (after balance + spend checks) so early-return paths wrote logs with no cycleId.
        val cycleId = Uuid.random().toString()
        LoggingContext.withContext(
            LoggingContext.SERVICE to "marketdump",
            LoggingContext.WORKER to HealthWorkerNames.ANALYSIS_CYCLE,
            LoggingContext.CYCLE_ID to cycleId,
            LoggingContext.TRADING_MODE to config.tradingMode.name,
            LoggingContext.OPERATING_PHASE to config.operatingPhase.name,
        ) {
            runCycleWithContext(cycleId)
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun runCycleWithContext(cycleId: String) {
        telemetry?.event(
            eventType = EventType.CYCLE_STARTED,
            severity = Severity.INFO,
            message = "Analysis cycle started",
            attrs = mapOf("intervalMinutes" to config.analysisCycleIntervalMinutes.toString()),
        )
        var totalProviderSuccesses = 0
        // Dark-lane heartbeat: successful dark journal saves this cycle. Surfaced on CYCLE_COMPLETED so
        // a telemetry-only sweep can finally SEE a dead dark lane (pre-push review P2: every dark-lane
        // failure was container-log-only; healthy = 1 per analyzed symbol, 0 = the accrual is stalled).
        var darkEvaluationsWritten = 0
        val cycleDuration = measureTime {
            val balance = tradeExecutor.getBalance()
            runtimeSnapshot?.updatePortfolio(balance, Clock.System.now())
            if (balance.totalEquityUsd <= 0) {
                logger.error { "Skipping cycle — portfolio equity is zero (balance unavailable or empty)" }
                telemetry?.event(
                    eventType = EventType.CYCLE_SKIPPED_ZERO_EQUITY,
                    severity = Severity.ERROR,
                    message = "Cycle skipped: portfolio equity is zero",
                )
                return
            }

            // The AI spend cap only guards the provider path; a provider-free source spends $0
            // and must not be blocked by a stale cap state. A tripped cap no longer aborts the
            // whole cycle: the committee/trade path is blocked, but the DARK trend-evaluation
            // lane still runs for every symbol — otherwise the Gate-B population would be
            // AI-spend-conditioned (Codex code review P0).
            var spendCapBlocked = false
            if (providerAnalysisRequired) {
                val utcMidnight = Clock.System.now().toLocalDateTime(TimeZone.UTC).date
                    .atStartOfDayIn(TimeZone.UTC)
                val dailySpendUsd = aiCallAuditRepo.totalCostSince(utcMidnight)
                if (dailySpendUsd >= config.aiDailySpendCapUsd) {
                    logger.error {
                        "Daily AI spend cap exceeded ($%.2f ≥ $%.2f USD) — activating AI_PROVIDERS_UNAVAILABLE until UTC midnight"
                            .format(dailySpendUsd, config.aiDailySpendCapUsd)
                    }
                    telemetry?.event(
                        eventType = EventType.AI_SPEND_CAP_REACHED,
                        severity = Severity.ERROR,
                        message = "Daily AI spend cap exceeded — activating AI_PROVIDERS_UNAVAILABLE",
                        attrs = mapOf(
                            "dailySpendUsd" to "%.4f".format(dailySpendUsd),
                            "capUsd" to "%.4f".format(config.aiDailySpendCapUsd),
                        ),
                    )
                    telemetry?.event(
                        eventType = EventType.CYCLE_SKIPPED_SPEND_CAP,
                        severity = Severity.ERROR,
                        message = "Cycle skipped: daily AI spend cap reached (dark evaluation lane still runs)",
                    )
                    riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
                    spendCapBlocked = true
                }
            } else {
                // Trend mode is provider-free: a durable AI_PROVIDERS_UNAVAILABLE fallback from a
                // past provider outage must never block a path that no longer uses providers
                // (Codex plan review: deactivate explicitly on entering the provider-free path;
                // idempotent, runs before the cycle's fallback snapshot below).
                riskManager.deactivateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
            }

            // Fail-closed: a FAILED positions read must NOT be treated as a flat account — opening on a
            // false-flat would unintentionally average into a live position (Bybit one-way mode). Skip the
            // cycle instead. The heartbeat is still recorded by runCycleSafe, so the watchdog isn't tripped.
            val openPositions = tradeExecutor.getOpenPositionsOrNull()
            if (openPositions == null) {
                logger.warn { "Open-positions read unavailable — skipping cycle (failed read, not treated as flat)" }
                telemetry?.event(
                    eventType = EventType.CYCLE_SKIPPED_POSITIONS_UNAVAILABLE,
                    severity = Severity.WARN,
                    message = "Cycle skipped: open-positions read unavailable (failed exchange read, not treated as flat)",
                )
                return
            }
            val fallbacks = riskManager.activeFallbackStates()
            val symbols = tradingUniverse.tradingSymbols()

            for (symbol in symbols) {
                LoggingContext.withContext(LoggingContext.SYMBOL to symbol) {
                    // Cooldown SNAPSHOT at the same point v1 read it — before context build and
                    // the dark resolve — so cooldown expiry during those calls cannot let a cycle
                    // trade that v1 would have skipped (Codex round-3 P1: no live-timing drift).
                    val hasOpenPosition = openPositions.any { it.symbol == symbol }
                    val inCooldown = !hasOpenPosition && riskManager.isInCooldown(symbol)

                    // Position-stacking guard moved into DecisionEngineImpl (Phase 1a):
                    // analyze even when a position is open so reversal/regime-shift
                    // signals are captured in analysis_results and non_actions for
                    // future PositionManager (ADR-003 §11.2, Phase 1b).
                    val inputs = analysisContextBuilder.build(symbol, openPositions, balance, fallbacks, cycleId)
                    // Observation upper bound for candle-derived synthetic prices: the builder's
                    // fetches all completed by now, so a synthetic close was observed AT LATEST
                    // here (real exchange ticks keep their own timestamps; Codex round-4 P0).
                    val contextBuiltAt = Clock.System.now()

                    // DARK trend-evaluation lane FIRST — before EVERY gate, including the live
                    // cooldown: the journal is the gate-free decision population, and the offline
                    // chronological simulation re-applies occupancy/cooldowns itself. Journaling
                    // after any live gate would condition Gate-B data on the LIVE strategy's
                    // execution history (Codex code review P0, both rounds).
                    val decisionContext = DecisionContext(
                        symbol = symbol,
                        analysisResults = emptyList(),
                        latestEvents = inputs.decisionEvents,
                        portfolioBalance = balance,
                        openPositions = openPositions,
                        autonomyPhase = config.operatingPhase,
                        activeFallbacks = fallbacks,
                        cycleId = cycleId,
                        marketSnapshot = inputs.context.marketSnapshot,
                    )

                    // TREND single-resolve (Codex round-4 P1): resolve ONCE pre-gates; the SAME
                    // resolution feeds the gate-free journal AND the engine (via the context
                    // pass-through), so measurement can never change the trade it measures.
                    // Committee mode: null — the engine resolves the committee itself.
                    val preResolvedTrend = if (tradingSourceKind == DirectionSourceKind.TREND) {
                        runSuspendCatching { directionSource?.resolve(decisionContext) }
                            .onFailure { e -> logger.warn(e) { "Pre-gate trend resolve failed for $symbol — engine will resolve" } }
                            .getOrNull()
                    } else {
                        null
                    }
                    if (journalDarkTrendEvaluation(decisionContext, symbol, cycleId, contextBuiltAt, preResolvedTrend)) {
                        darkEvaluationsWritten++
                    }

                    // Cooldown is an execution gate, not an analysis gate: symbols with
                    // an open position still get analyzed so reversal evidence is captured
                    // (DecisionEngineImpl returns NoAction for them anyway). Applied from the
                    // snapshot taken BEFORE the dark journal (see above).
                    if (inCooldown) {
                        logger.debug { "Skipping $symbol — in cooldown (flat symbol)" }
                        return@withContext
                    }

                    if (spendCapBlocked) return@withContext

                    // Skip only when the symbol is genuinely data-empty. Unlike the old 200-tick
                    // gate, a symbol with klines (or even just a known price) but no raw tick rows
                    // is still analyzed — that flat-tick gate was the context-starvation bug.
                    if (!inputs.hasMarketData) {
                        logger.debug { "Skipping $symbol — no market data (candles, price, or curated events)" }
                        return@withContext
                    }

                    // Provider fan-out ONLY for a source that consumes it — trend mode never
                    // calls providers, pays nothing, and persists no analysis_results.
                    val (results, successes) = if (providerAnalysisRequired) {
                        analyzeSymbol(symbol, inputs.context, cycleId)
                    } else {
                        emptyList<AnalysisResult>() to 0
                    }
                    totalProviderSuccesses += successes

                    if (providerAnalysisRequired && results.isEmpty()) return@withContext

                    val outcome = decisionEngine.evaluate(
                        decisionContext.copy(analysisResults = results, preResolvedDirection = preResolvedTrend),
                    )

                    // TRADING lane journal BEFORE the decision tail executes anything — the row
                    // carries the source's actual DirectionResolution (direction/score/evidence/
                    // feature timing survive downstream blocks; Codex code review P0).
                    journalTradingEvaluation(outcome, decisionContext, symbol, cycleId, contextBuiltAt)
                    handleDecisionResult(outcome, symbol, cycleId)
                }
            }

            // Fallback recovery: provider-success accounting is meaningless on a provider-free
            // path — totalProviderSuccesses is 0 BY DESIGN in trend mode and must not trip
            // AI_PROVIDERS_UNAVAILABLE (Codex plan review). Same on a SPEND-CAPPED cycle: providers
            // were never attempted (successes=0 by construction), so the recovery branch would log a
            // FALSE "All providers failed" ERROR and re-activate the fallback a second time every
            // capped cycle (duplicate FALLBACK_ACTIVATED telemetry — pre-push review P2). The cap
            // path already activated the fallback once at detection; restore the v1 footprint.
            if (providerAnalysisRequired && !spendCapBlocked) {
                if (totalProviderSuccesses >= 2) {
                    riskManager.deactivateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
                } else if (totalProviderSuccesses == 0) {
                    logger.error { "All providers failed for all symbols — activating AI_PROVIDERS_UNAVAILABLE fallback" }
                    riskManager.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
                }
            }
        }
        logger.info { "Analysis cycle completed in $cycleDuration" }
        telemetry?.event(
            eventType = EventType.CYCLE_COMPLETED,
            severity = Severity.INFO,
            message = "Analysis cycle completed",
            attrs = mapOf(
                "durationMs" to cycleDuration.inWholeMilliseconds.toString(),
                "providerSuccesses" to totalProviderSuccesses.toString(),
                "darkEvaluations" to darkEvaluationsWritten.toString(),
            ),
        )
    }

    private suspend fun analyzeSymbol(
        symbol: String,
        context: AnalysisContext,
        cycleId: String,
    ): Pair<List<AnalysisResult>, Int> {
        // Bug 2 fix: was `scope.async { providers.map { scope.async { ... } } }`.
        // The outer scope.async launched from the long-lived worker scope, dropping
        // MDC (cycleId, symbol) set by the surrounding LoggingContext.withContext.
        // Switch to a local coroutineScope so children inherit the calling
        // coroutine's context, with explicit MDCContext() to capture the current MDC
        // map at the boundary into each async sibling.
        val rawResults = coroutineScope {
            providers.map { provider ->
                async(MDCContext()) {
                    LoggingContext.withContext(
                        LoggingContext.PROVIDER to provider.name,
                        LoggingContext.MODEL_ID to provider.modelId,
                    ) { runProvider(provider, context) }
                }
            }.awaitAll()
        }.filterNotNull()
        // Stamp the worker's cycleId AND the analyzed symbol onto every result. cycleId lets
        // Phase 3a calibration join decision_outcomes → decisions.source_cycle_id →
        // analysis_results.cycle_id; symbol keeps per-symbol attribution even when a provider
        // returns no signals (primary_symbol would otherwise be null). Providers stay cycle-agnostic.
        val results = rawResults.map { it.copy(cycleId = cycleId, symbol = symbol) }

        // Persist each result
        for (result in results) {
            runSuspendCatching { analysisResultRepo.save(result) }
                .onFailure { e -> logger.warn(e) { "Failed to persist analysis result from ${result.provider}" } }
        }

        logger.info { "Analyzed $symbol: ${results.size}/${providers.size} providers succeeded" }
        return results to results.size
    }

    private suspend fun runProvider(provider: AiAnalysisProvider, context: AnalysisContext): AnalysisResult? {
        return runSuspendCatching {
            val result: AnalysisResult
            val duration = measureTime { result = provider.analyzeMarketData(context) }
            logger.debug { "Provider ${provider.name} analyzed ${context.symbol} in $duration" }
            telemetry?.event(
                eventType = EventType.AI_CALL_LATENCY,
                severity = Severity.INFO,
                message = "AI provider call succeeded",
                attrs = mapOf("latencyMs" to duration.inWholeMilliseconds.toString()),
            )
            if (result.responseRepaired) {
                // Provider returned a valid object wrapped in non-JSON (e.g. a stray trailing
                // brace). The vote was kept (parse succeeded), but surface it as WARN so a
                // provider's malformed-wrapping habit stays visible instead of hiding behind
                // SUCCESS. provider/symbol/cycleId come from the surrounding LoggingContext.
                telemetry?.event(
                    eventType = EventType.PROVIDER_RESPONSE_REPAIRED,
                    severity = Severity.WARN,
                    message = "AI provider response needed repair (stripped non-JSON wrapping)",
                    attrs = mapOf("droppedChars" to result.responseDroppedChars.toString()),
                )
            }
            result
        }.getOrElse { e ->
            logger.warn(e) { "Provider ${provider.name} failed for ${context.symbol}" }
            telemetry?.event(
                eventType = EventType.PROVIDER_FAILED,
                severity = Severity.WARN,
                message = "AI provider call failed",
                attrs = mapOf("exceptionClass" to (e::class.simpleName ?: "Exception")),
                throwable = e,
            )
            null
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun handleDecisionResult(result: DecisionEngineResult, symbol: String, cycleId: String) {
        when (result) {
            is DecisionEngineResult.Trade -> {
                val decision = result.decision
                // Save decision FIRST for audit trail
                runSuspendCatching { decisionRepo.save(decision) }
                    .getOrElse { e ->
                        logger.error(e) { "Failed to persist decision for $symbol — aborting execution" }
                        return
                    }
                LoggingContext.withContext(LoggingContext.DECISION_ID to decision.id) {
                    executeTrade(decision, symbol)
                }
                // Set cooldown regardless of execution outcome
                riskManager.setCooldown(symbol)
            }

            is DecisionEngineResult.NoAction -> {
                logger.info { "NoAction for $symbol: ${result.reason}" }
                val direction = result.consideredDirection
                val entryPrice = result.hypotheticalEntryPrice
                if (direction != null && entryPrice != null) {
                    runSuspendCatching {
                        nonActionRepo.save(
                            NonActionRecord(
                                id = Uuid.random().toString(),
                                timestamp = Clock.System.now(),
                                symbol = symbol,
                                consideredDirection = direction,
                                rejectionReason = result.reason,
                                signalConfidence = result.signalConfidence,
                                hypotheticalEntryPrice = entryPrice,
                                cycleId = cycleId,
                                directionSource = tradingSourceKind,
                                executionMode = config.executionMode,
                                directionStrength = result.directionStrength,
                            ),
                        )
                    }.onFailure { e -> logger.warn(e) { "Failed to persist non-action record for $symbol" } }
                }
            }

            is DecisionEngineResult.RequiresApproval -> {
                logger.warn { "Decision for $symbol requires manual approval: ${result.reason}" }
                runSuspendCatching { decisionRepo.save(result.decision) }
                    .onFailure { e -> logger.warn(e) { "Failed to persist approval-pending decision for $symbol" } }
            }

            is DecisionEngineResult.BlockedByFallback -> {
                logger.info { "Decision for $symbol blocked by fallback: ${result.trigger}" }
                if (result.trigger == FallbackTrigger.LOSS_CLUSTERING) {
                    // Loop 25: an OPEN was suppressed while the global loss-clustering halt was active.
                    // (TRADING_HALTED is enforced at DecisionEngineImpl's open fallback gate; this is the
                    // anti-whipsaw-specific visibility for it.)
                    telemetry?.event(
                        eventType = EventType.ANTI_WHIPSAW_GLOBAL_BLOCKED,
                        severity = Severity.INFO,
                        message = "Anti-whipsaw: OPEN blocked — global loss-clustering halt active",
                        attrs = mapOf("symbol" to symbol, "trigger" to result.trigger.name),
                    )
                }
            }
        }
    }

    private suspend fun executeTrade(decision: TradingDecision, symbol: String) {
        runSuspendCatching {
            val execResult = tradeExecutor.openPosition(decision)
            val msg = execResult.message.orEmpty()
            val direction = decisionDirection(decision)
            when {
                execResult.status == ExecutionStatus.REJECTED && msg.startsWith("late_close") -> {
                    logger.info { "late_close $symbol: position already closed by exchange (decision ${decision.id} saved)" }
                    telemetry?.event(
                        eventType = EventType.LATE_CLOSE_DETECTED,
                        severity = Severity.INFO,
                        message = "Position already closed by exchange",
                        attrs = mapOf("direction" to direction, "executionStatus" to execResult.status.name),
                    )
                }
                execResult.status == ExecutionStatus.ACCEPTED || execResult.status == ExecutionStatus.FILLED -> {
                    logger.info { "Executed $direction $symbol: ${execResult.status} (order: ${execResult.orderId})" }
                    telemetry?.event(
                        eventType = EventType.TRADE_EXECUTED,
                        severity = Severity.INFO,
                        message = "Trade executed",
                        attrs = mapOf(
                            "direction" to direction,
                            "orderId" to (execResult.orderId ?: ""),
                            "executionStatus" to execResult.status.name,
                        ),
                    )
                }
                else -> {
                    logger.warn { "Execution unexpected for $symbol: ${execResult.status} $msg" }
                    telemetry?.event(
                        eventType = EventType.TRADE_REJECTED,
                        severity = Severity.WARN,
                        message = "Trade execution unexpected status",
                        attrs = mapOf(
                            "direction" to direction,
                            "executionStatus" to execResult.status.name,
                            "executionMessage" to msg,
                        ),
                    )
                    // Failed Open never created a position; flip isOpen now so the outcome
                    // reconciler doesn't wait `outcomeOrphanHours` before writing UNKNOWN.
                    if (decision is TradingDecision.OpenLong || decision is TradingDecision.OpenShort) {
                        runSuspendCatching { decisionRepo.markClosed(decision.id) }
                    }
                }
            }
        }.onFailure { e ->
            logger.error(e) { "Trade execution failed for $symbol (decision ${decision.id} saved)" }
            telemetry?.event(
                eventType = EventType.TRADE_REJECTED,
                severity = Severity.ERROR,
                message = "Trade execution threw exception",
                attrs = mapOf(
                    "direction" to decisionDirection(decision),
                    "exceptionClass" to (e::class.simpleName ?: "Exception"),
                ),
                throwable = e,
            )
            if (decision is TradingDecision.OpenLong || decision is TradingDecision.OpenShort) {
                runSuspendCatching { decisionRepo.markClosed(decision.id) }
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

    // --- v2 direction-evaluation journal (measurement only; never breaks the cycle) ---

    /**
     * Journal the TRADING lane from the engine outcome's carried [DirectionResolution] — the
     * source's ACTUAL resolution (direction/score/evidence/feature timing) survives every
     * downstream block (fallback, ATR, risk, reversal skip) and reversal closes journal too.
     * Runs BEFORE execution. The outcome-only fallback path exists for results constructed
     * without a resolution (defensive; tests/legacy).
     */
    @OptIn(ExperimentalUuidApi::class)
    private suspend fun journalTradingEvaluation(
        result: DecisionEngineResult,
        context: DecisionContext,
        symbol: String,
        cycleId: String,
        contextBuiltAt: Instant,
    ) {
        val repo = directionEvaluationRepo ?: return
        val now = Clock.System.now()

        // The observed price tick backs EVERY row's signalPrice/signalPriceObservedAt — including
        // RequiresApproval and BlockedByFallback, which carry no price on the result itself
        // (Codex code review P0: lookahead-safe replay needs price timing on all trading rows).
        val latestTick = context.latestEvents
            .filterIsInstance<MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }
        // Synthetic candle-derived ticks (source=INTERNAL) carry the CANDLE START time but a
        // close price fetched later — stamping the candle time would let replay treat
        // intra-candle future data as available at candle start (Codex round-3/4 P0). Their
        // TRUE observation upper bound is the context-build completion instant, so stamp that;
        // real exchange ticks keep their own timestamps.
        val tickObservedAt = latestTick?.let { if (it.source != DataSource.INTERNAL) it.timestamp else contextBuiltAt }

        val resolution = when (result) {
            is DecisionEngineResult.Trade -> result.resolution
            is DecisionEngineResult.NoAction -> result.resolution
            is DecisionEngineResult.RequiresApproval -> result.resolution
            is DecisionEngineResult.BlockedByFallback -> result.resolution
        }
        val outcomeReason = when (result) {
            is DecisionEngineResult.Trade ->
                if (result.decision is TradingDecision.CloseLong || result.decision is TradingDecision.CloseShort) "reversal_close" else null
            is DecisionEngineResult.NoAction -> result.reason
            is DecisionEngineResult.RequiresApproval -> "requires_approval"
            is DecisionEngineResult.BlockedByFallback -> "blocked_by_fallback:${result.trigger.name}"
        }
        val resultPrice = when (result) {
            is DecisionEngineResult.Trade -> when (val d = result.decision) {
                is TradingDecision.OpenLong -> d.entryPrice
                is TradingDecision.OpenShort -> d.entryPrice
                is TradingDecision.CloseLong -> d.exitPrice
                is TradingDecision.CloseShort -> d.exitPrice
                else -> null
            }
            is DecisionEngineResult.NoAction -> result.hypotheticalEntryPrice
            else -> null
        }
        val signalPrice = resultPrice ?: latestTick?.price

        val record = when (resolution) {
            is DirectionResolution.Directional -> DirectionEvaluationRecord(
                id = Uuid.random().toString(),
                cycleId = cycleId,
                symbol = symbol,
                evaluatedAt = now,
                directionSource = resolution.source,
                executionMode = config.executionMode,
                resolvedDirection = resolution.direction,
                score = resolution.score,
                signalPrice = signalPrice,
                signalPriceObservedAt = tickObservedAt,
                variant = if (resolution.source == DirectionSourceKind.TREND) config.trendVariant else null,
                reason = outcomeReason,
                evidence = resolution.evidence,
                featureAsOf = resolution.featureAsOfMs?.let { Instant.fromEpochMilliseconds(it) },
                dark = false,
            )
            is DirectionResolution.NoDirection -> DirectionEvaluationRecord(
                id = Uuid.random().toString(),
                cycleId = cycleId,
                symbol = symbol,
                evaluatedAt = now,
                directionSource = resolution.source,
                executionMode = config.executionMode,
                consideredDirection = resolution.consideredDirection,
                score = resolution.score ?: resolution.directionStrength,
                signalPrice = resolution.hypotheticalEntryPrice ?: signalPrice,
                signalPriceObservedAt = tickObservedAt,
                variant = if (resolution.source == DirectionSourceKind.TREND) config.trendVariant else null,
                reason = outcomeReason ?: resolution.reason,
                evidence = resolution.evidence,
                featureAsOf = resolution.featureAsOfMs?.let { Instant.fromEpochMilliseconds(it) },
                dark = false,
            )
            null -> when (result) {
                // Defensive fallback: journal what the outcome alone tells us.
                is DecisionEngineResult.NoAction -> DirectionEvaluationRecord(
                    id = Uuid.random().toString(),
                    cycleId = cycleId,
                    symbol = symbol,
                    evaluatedAt = now,
                    directionSource = tradingSourceKind,
                    executionMode = config.executionMode,
                    consideredDirection = result.consideredDirection,
                    score = result.signalConfidence ?: result.directionStrength,
                    signalPrice = result.hypotheticalEntryPrice ?: signalPrice,
                    signalPriceObservedAt = tickObservedAt,
                    variant = if (tradingSourceKind == DirectionSourceKind.TREND) config.trendVariant else null,
                    reason = result.reason,
                    dark = false,
                )
                else -> null
            }
        }

        record?.let {
            runSuspendCatching { repo.save(it) }
                .onFailure { e -> logger.warn(e) { "Failed to journal trading direction evaluation for $symbol" } }
        }
    }

    /**
     * Journal the DARK trend lane: what the trend rule WOULD have decided this cycle,
     * BEFORE any live gate — the exact provider-free, gate-free decision population the
     * Gate-B sweep is registered against. Runs in BOTH trading modes: in TREND mode it
     * reuses [preResolved] (the trading source's own single resolve — journal == trade);
     * in committee mode it resolves the separate trend-evaluation source itself.
     * Disabled only by [AppConfig.darkTrendEvaluationEnabled].
     *
     * Returns true iff a row was SUCCESSFULLY persisted — consumed only by the CYCLE_COMPLETED
     * `darkEvaluations` heartbeat attr (record shape, ordering, pre-gate position and exception
     * swallowing are UNCHANGED; the return value is purely observability).
     */
    @OptIn(ExperimentalUuidApi::class)
    private suspend fun journalDarkTrendEvaluation(
        context: DecisionContext,
        symbol: String,
        cycleId: String,
        contextBuiltAt: Instant,
        preResolved: DirectionResolution? = null,
    ): Boolean {
        if (!config.darkTrendEvaluationEnabled) return false
        val src = trendEvaluationSource ?: return false
        val repo = directionEvaluationRepo ?: return false
        // Runs in BOTH trading modes: the dark lane is the GATE-FREE population, while the
        // trading-lane row only exists for symbols that survive cooldown/data gates. In TREND
        // mode [preResolved] is the trading source's own single resolve (journal == trade —
        // measurement never changes what it measures); committee mode resolves the trend
        // evaluation source here (a different source — cannot affect the committee trade).

        return runSuspendCatching {
            val latestTick = context.latestEvents
                .filterIsInstance<MarketEvent.PriceUpdate>()
                .filter { it.symbol == symbol }
                .maxByOrNull { it.timestamp }
            // Synthetic candle-derived ticks stamp the context-build completion instant, never
            // the candle start (see journalTradingEvaluation — Codex round-3/4 P0).
            val tickObservedAt = latestTick?.let { if (it.source != DataSource.INTERNAL) it.timestamp else contextBuiltAt }
            val resolution = preResolved ?: src.resolve(context)
            // Timing honesty (Codex code review P0): featureAsOf is the RESOLUTION's own as-of
            // stamp (candle cutoff), never a worker-side clock read; evaluatedAt is captured
            // AFTER resolve() completes, so it can never predate the features it describes.
            val evaluatedAt = Clock.System.now()
            val record = when (val r = resolution) {
                is DirectionResolution.Directional -> DirectionEvaluationRecord(
                    id = Uuid.random().toString(),
                    cycleId = cycleId,
                    symbol = symbol,
                    evaluatedAt = evaluatedAt,
                    directionSource = DirectionSourceKind.TREND,
                    executionMode = config.executionMode,
                    resolvedDirection = r.direction,
                    score = r.score,
                    signalPrice = latestTick?.price,
                    signalPriceObservedAt = tickObservedAt,
                    variant = config.trendVariant,
                    evidence = r.evidence,
                    featureAsOf = r.featureAsOfMs?.let { Instant.fromEpochMilliseconds(it) },
                    dark = true,
                )
                is DirectionResolution.NoDirection -> DirectionEvaluationRecord(
                    id = Uuid.random().toString(),
                    cycleId = cycleId,
                    symbol = symbol,
                    evaluatedAt = evaluatedAt,
                    directionSource = DirectionSourceKind.TREND,
                    executionMode = config.executionMode,
                    consideredDirection = r.consideredDirection,
                    // Source-native strength survives on veto rows, exactly as in the trading lane.
                    score = r.score ?: r.directionStrength,
                    signalPrice = r.hypotheticalEntryPrice ?: latestTick?.price,
                    signalPriceObservedAt = tickObservedAt,
                    variant = config.trendVariant,
                    reason = r.reason,
                    evidence = r.evidence,
                    featureAsOf = r.featureAsOfMs?.let { Instant.fromEpochMilliseconds(it) },
                    dark = true,
                )
            }
            repo.save(record)
        }.onFailure { e -> logger.warn(e) { "Dark trend evaluation failed for $symbol (journal-only, cycle unaffected)" } }
            .isSuccess
    }
}
