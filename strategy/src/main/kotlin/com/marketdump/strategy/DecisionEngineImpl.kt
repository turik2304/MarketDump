package com.marketdump.strategy

import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.TradingMode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * Evaluates analysis consensus and risk to produce trading decisions (ADR-001 §8).
 *
 * Pipeline: analysisResults → consensus check → build ProposedDecision → risk gate → decision
 * Expects orchestration (AI calls, context building) to happen BEFORE evaluate().
 */
internal class DecisionEngineImpl(
    private val riskManager: RiskManager,
    private val reversalGuard: ReversalGuard,
    private val config: AppConfig,
    private val modelPerformanceRepo: ModelPerformanceRepository,
    // C.P0: volatility-adaptive exits. Constructor-defaulted so existing tests/DI keep compiling.
    private val atrExitPlanner: AtrExitPlanner = AtrExitPlanner(config),
) : DecisionEngine {

    /**
     * Reader-side frozen-policy gate (ADR-001 §11.5.1): below
     * [AppConfig.minOutcomesForSelfTeaching] samples the snapshot is treated as
     * neutral (weight = 1.0), so consensus reduces to the pre-calibration path.
     * Mirrors [com.marketdump.santiment.signal.CompositeSignalDetector]'s
     * `resolveConfidence` gate for signals.
     */
    private fun ModelPerformanceSnapshot?.effectiveTrust(): Double {
        if (this == null) return 1.0
        if (sampleCount < config.minOutcomesForSelfTeaching) return 1.0
        return trustWeight
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun evaluate(context: DecisionContext): DecisionEngineResult {
        val symbol = context.symbol

        // Fallback check is now per-direction (ADR-005 §4.7). The held-position branch
        // below makes its own CLOSE-direction check; flat symbols get the OPEN check
        // at the entry-emission point. We intentionally do NOT gate at the top of
        // evaluate() any more — that would block closes during TRADING_HALTED.

        // Deduplicate analysis results: latest per model (ADR-001 §8.2 counts per model)
        val latestPerModel = context.analysisResults
            .groupBy { it.modelId }
            .mapValues { (_, results) -> results.maxByOrNull { it.timestamp }!! }
            .values.toList()

        // Extract signals only from deduplicated results
        val symbolSignals = latestPerModel.flatMap { it.signals }.filter { it.symbol == symbol }

        if (symbolSignals.isEmpty()) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "No signals for $symbol",
                signalConfidence = 0.0,
            )
        }

        // Load latest trust snapshot per model (ADR-001 §11.5). Empty map → unweighted path.
        val trustByModel = try {
            modelPerformanceRepo.findLatestAll().associateBy { it.modelId }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to load model performance snapshots; falling back to unweighted consensus" }
            emptyMap()
        }

        // Consensus check: one vote per model, weighted by per-model trust (ADR-001 §11.5.2)
        data class ProviderVote(
            val modelId: String,
            val direction: SignalDirection,
            val avgSignalConfidence: Double,
            val trustWeight: Double,
        )

        val providerVotes = latestPerModel.mapNotNull { latest ->
            val direction = ProviderVoteResolver.resolveVote(latest, symbol) ?: return@mapNotNull null
            val providerSignals = latest.signals.filter { it.symbol == symbol }
            val avgConf = providerSignals.filter { it.direction == direction }.map { it.confidence }.average()
            val trust = trustByModel[latest.modelId].effectiveTrust()
            ProviderVote(latest.modelId, direction, avgConf, trust)
        }

        val totalProviders = providerVotes.size

        // Minimum provider guard: need at least 2 providers for consensus (ADR-001 §8.2)
        if (totalProviders < 2) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Insufficient providers ($totalProviders) — need at least 2 for consensus",
                signalConfidence = symbolSignals.map { it.confidence }.average(),
            )
        }

        // Weighted consensus: neutrals remain in the denominator, so a single strong
        // weighted vote can't pass minConsensusRatio when two models abstained.
        // When all trust = 1.0 this reduces exactly to the legacy unweighted counts.
        val weightedLong = providerVotes.filter { it.direction == SignalDirection.LONG }.sumOf { it.trustWeight }
        val weightedShort = providerVotes.filter { it.direction == SignalDirection.SHORT }.sumOf { it.trustWeight }
        val weightedNeutral = providerVotes.filter { it.direction == SignalDirection.NEUTRAL }.sumOf { it.trustWeight }
        val totalWeight = weightedLong + weightedShort + weightedNeutral

        val consensusDirection: SignalDirection
        val consensusWeight: Double

        if (weightedLong > weightedShort) {
            consensusDirection = SignalDirection.LONG
            consensusWeight = weightedLong
        } else if (weightedShort > weightedLong) {
            consensusDirection = SignalDirection.SHORT
            consensusWeight = weightedShort
        } else {
            val longVotes = providerVotes.count { it.direction == SignalDirection.LONG }
            val shortVotes = providerVotes.count { it.direction == SignalDirection.SHORT }
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "No directional consensus (tied weighted: long=${"%.2f".format(weightedLong)}, short=${"%.2f".format(weightedShort)} from $totalProviders providers [${longVotes}L/${shortVotes}S])",
                signalConfidence = symbolSignals.map { it.confidence }.average(),
                consideredDirection = SignalDirection.NEUTRAL,
            )
        }

        // Latest price for this symbol, computed BEFORE the rejection gates so a threshold-rejected
        // NoAction can still record the would-be entry. non_actions persistence gates on a non-null
        // hypotheticalEntryPrice (AnalysisCycleWorker), so omitting it here silently drops the record.
        val entryPrice = context.latestEvents
            .filterIsInstance<com.marketdump.core.model.MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }?.price ?: 0.0

        val consensusRatio = if (totalWeight > 0.0) consensusWeight / totalWeight else 0.0
        if (consensusRatio < config.minConsensusRatio) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Consensus ${String.format("%.0f", consensusRatio * 100)}% below minimum ${String.format("%.0f", config.minConsensusRatio * 100)}%",
                signalConfidence = symbolSignals.map { it.confidence }.average(),
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
            )
        }

        // Trust-weighted confidence across agreeing providers. When all trust = 1.0,
        // Σ(w·c) / Σ(w) == mean(c) — identical to the legacy uniform average.
        val agreeing = providerVotes.filter { it.direction == consensusDirection }
        val agreeingWeight = agreeing.sumOf { it.trustWeight }
        val avgConfidence = if (agreeingWeight > 0.0) {
            agreeing.sumOf { it.trustWeight * it.avgSignalConfidence } / agreeingWeight
        } else {
            0.0
        }

        if (avgConfidence < config.minAverageConfidence) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Average confidence ${String.format("%.2f", avgConfidence)} below minimum ${config.minAverageConfidence}",
                signalConfidence = avgConfidence,
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
            )
        }

        // Build proposed decision for risk assessment
        val bestSignal = symbolSignals
            .filter { it.direction == consensusDirection }
            .maxByOrNull { it.confidence }!!

        // Position-awareness gate (ADR-005): delegate to ReversalGuard. The Guard
        // returns either a Close decision (threshold + persistence met) or a Skip
        // with a structured reason. Shadow-mode rows flow through the NoAction
        // path so the worker persists them via the standard handler.
        val existingPosition = context.openPositions.firstOrNull { it.symbol == symbol }
        if (existingPosition != null) {
            val recordedPrice = entryPrice.takeIf { it > 0 }
                ?: existingPosition.markPrice?.takeIf { it > 0 }
                ?: existingPosition.entryPrice.takeIf { it > 0 } ?: 0.0
            val outcome = reversalGuard.evaluate(
                symbol = symbol,
                existingPosition = existingPosition,
                consensusDirection = consensusDirection,
                avgConfidence = avgConfidence,
                recordedPrice = recordedPrice,
                consensusRatio = consensusRatio,
                triggeringSignalIds = symbolSignals.mapNotNull { it.signalType },
            )
            return when (outcome) {
                is ReversalGuard.Outcome.Close -> {
                    // Directional fallback gate (ADR-005 §4.7)
                    if (!riskManager.isTradingAllowed(symbol, TradeAction.CLOSE)) {
                        val trigger = riskManager.activeFallbackStates().firstOrNull()?.trigger
                            ?: FallbackTrigger.AI_PROVIDERS_UNAVAILABLE
                        return DecisionEngineResult.BlockedByFallback(symbol, trigger)
                    }
                    // Supervised-live approval gate (ADR-005 §4.6)
                    if (config.operatingPhase == OperatingPhase.SUPERVISED_LIVE) {
                        return DecisionEngineResult.RequiresApproval(
                            outcome.decision,
                            "Reversal close requires operator approval in supervised-live mode",
                        )
                    }
                    logger.info {
                        "Reversal close $symbol: ${existingPosition.side} → $consensusDirection " +
                            "(consensus ${String.format("%.0f", consensusRatio * 100)}%, " +
                            "confidence ${String.format("%.2f", avgConfidence)})"
                    }
                    DecisionEngineResult.Trade(outcome.decision)
                }
                is ReversalGuard.Outcome.Skip -> DecisionEngineResult.NoAction(
                    symbol = symbol,
                    reason = outcome.reason,
                    signalConfidence = avgConfidence,
                    consideredDirection = consensusDirection,
                    hypotheticalEntryPrice = recordedPrice.takeIf { it > 0 },
                )
            }
        }

        // Open-direction fallback gate (ADR-005 §4.7). Runs only on the flat-symbol
        // path so that TRADING_HALTED / FROZEN_POLICY do not also kill closes above.
        if (!riskManager.isTradingAllowed(symbol, TradeAction.OPEN)) {
            val trigger = riskManager.activeFallbackStates().firstOrNull()?.trigger
                ?: FallbackTrigger.AI_PROVIDERS_UNAVAILABLE
            return DecisionEngineResult.BlockedByFallback(symbol, trigger)
        }

        // Exit geometry (SL + optional TP override).
        // Fixed path (ADR-001 §9.1): SL distance = entry * maxRiskPerTrade% / positionSize% (~20%), TP +3%.
        // C.P0 (flag-gated): when exitAtrEnabled, derive volatility-adaptive SL/TP from candle ATR instead.
        val fixedSlPercent = config.maxRiskPerTradePercent / config.maxPositionSizePercent
        val fixedStopLossPrice = when (consensusDirection) {
            SignalDirection.LONG -> entryPrice * (1.0 - fixedSlPercent)
            SignalDirection.SHORT -> entryPrice * (1.0 + fixedSlPercent)
            SignalDirection.NEUTRAL -> entryPrice
        }

        val stopLossPrice: Double
        val targetPriceOverride: Double?
        if (config.exitAtrEnabled) {
            when (val exit = atrExitPlanner.plan(consensusDirection, entryPrice, context.marketSnapshot)) {
                is AtrExitPlanner.Result.Plan -> {
                    stopLossPrice = exit.stopLossPrice
                    targetPriceOverride = exit.targetPrice
                    logger.info {
                        "ATR exit $symbol $consensusDirection: stop=${String.format("%.2f", exit.stopPercent)}% " +
                            "(atr=${String.format("%.2f", exit.atrPercent)}% on ${exit.interval}), rr=${config.exitRewardRiskRatio}"
                    }
                }
                is AtrExitPlanner.Result.Unavailable -> {
                    if (config.exitAtrFallbackToFixed) {
                        logger.warn { "ATR exit unavailable for $symbol (${exit.reason}); falling back to fixed exits" }
                        stopLossPrice = fixedStopLossPrice
                        targetPriceOverride = null
                    } else {
                        return DecisionEngineResult.NoAction(
                            symbol = symbol,
                            reason = "ATR exit unavailable: ${exit.reason}",
                            signalConfidence = avgConfidence,
                            consideredDirection = consensusDirection,
                            hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
                        )
                    }
                }
            }
        } else {
            stopLossPrice = fixedStopLossPrice
            targetPriceOverride = null
        }

        val proposed = ProposedDecision(
            symbol = symbol,
            direction = consensusDirection,
            rationale = buildRationale(symbolSignals, consensusDirection),
            entryPrice = entryPrice,
            stopLossPrice = stopLossPrice,
            targetPrice = targetPriceOverride,
            requestedPositionSizePercent = config.maxPositionSizePercent,
            timeHorizon = bestSignal.timeHorizon,
            triggeredRules = symbolSignals.mapNotNull { it.signalType },
            confidenceBasis = context.analysisResults.associate { it.modelId to it.confidenceScore },
        )

        // Risk assessment
        val risk = riskManager.assess(proposed, context.portfolioBalance, context.openPositions)

        if (!risk.approved) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Risk assessment blocked: ${risk.blockingRules.joinToString("; ")}",
                signalConfidence = avgConfidence,
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = proposed.entryPrice,
            )
        }

        // Build trading decision
        val decisionId = Uuid.random().toString()
        val now = Clock.System.now()
        val positionSize = risk.recommendedPositionSizePercent ?: config.maxPositionSizePercent

        val decision: TradingDecision = when (consensusDirection) {
            SignalDirection.LONG -> TradingDecision.OpenLong(
                id = decisionId,
                timestamp = now,
                symbol = symbol,
                rationale = proposed.rationale,
                consensusScore = consensusRatio,
                riskScore = risk.riskScore,
                triggeringSignalIds = proposed.triggeredRules,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                entryPrice = proposed.entryPrice,
                targetPrice = proposed.targetPrice ?: (proposed.entryPrice * 1.03),
                stopLossPrice = proposed.stopLossPrice,
                positionSizePercent = positionSize,
                timeHorizon = proposed.timeHorizon,
                sourceCycleId = context.cycleId,
            )
            SignalDirection.SHORT -> TradingDecision.OpenShort(
                id = decisionId,
                timestamp = now,
                symbol = symbol,
                rationale = proposed.rationale,
                consensusScore = consensusRatio,
                riskScore = risk.riskScore,
                triggeringSignalIds = proposed.triggeredRules,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                entryPrice = proposed.entryPrice,
                targetPrice = proposed.targetPrice ?: (proposed.entryPrice * 0.97),
                stopLossPrice = proposed.stopLossPrice,
                positionSizePercent = positionSize,
                timeHorizon = proposed.timeHorizon,
                sourceCycleId = context.cycleId,
            )
            SignalDirection.NEUTRAL -> return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Neutral consensus",
                signalConfidence = avgConfidence,
            )
        }

        // Manual approval gate for supervised live mode
        if (risk.requiresManualApproval) {
            return DecisionEngineResult.RequiresApproval(decision, "Position size exceeds manual approval threshold")
        }

        logger.info { "Decision: ${consensusDirection.name} $symbol (consensus: ${String.format("%.0f", consensusRatio * 100)}%, confidence: ${String.format("%.2f", avgConfidence)})" }
        return DecisionEngineResult.Trade(decision)
    }

    private fun buildRationale(
        signals: List<com.marketdump.core.model.TradingSignal>,
        direction: SignalDirection,
    ): String {
        val agreeing = signals.filter { it.direction == direction }
        return agreeing.joinToString("; ") { "${it.signalType ?: "signal"}: ${it.rationale}" }
    }
}
