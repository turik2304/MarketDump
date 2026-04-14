package com.marketdump.strategy

import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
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
    private val config: AppConfig,
) : DecisionEngine {

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun evaluate(context: DecisionContext): DecisionEngineResult {
        val symbol = context.symbol

        // Check fallback state first
        if (!riskManager.isTradingAllowed(symbol)) {
            val fallbacks = riskManager.activeFallbackStates()
            val trigger = fallbacks.firstOrNull()?.trigger
                ?: com.marketdump.core.model.FallbackTrigger.AI_PROVIDERS_UNAVAILABLE
            return DecisionEngineResult.BlockedByFallback(symbol, trigger)
        }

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

        // Consensus check: one vote per model
        data class ProviderVote(val modelId: String, val direction: SignalDirection, val avgSignalConfidence: Double)

        val providerVotes = latestPerModel.mapNotNull { latest ->
                val providerSignals = latest.signals.filter { it.symbol == symbol }
                if (providerSignals.isEmpty()) return@mapNotNull null
                val longCount = providerSignals.count { it.direction == SignalDirection.LONG }
                val shortCount = providerSignals.count { it.direction == SignalDirection.SHORT }
                val direction = when {
                    longCount > shortCount -> SignalDirection.LONG
                    shortCount > longCount -> SignalDirection.SHORT
                    else -> SignalDirection.NEUTRAL
                }
                val avgConf = providerSignals.filter { it.direction == direction }.map { it.confidence }.average()
                ProviderVote(latest.modelId, direction, avgConf)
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

        val longVotes = providerVotes.count { it.direction == SignalDirection.LONG }
        val shortVotes = providerVotes.count { it.direction == SignalDirection.SHORT }
        val consensusDirection: SignalDirection
        val consensusCount: Int

        if (longVotes > shortVotes) {
            consensusDirection = SignalDirection.LONG
            consensusCount = longVotes
        } else if (shortVotes > longVotes) {
            consensusDirection = SignalDirection.SHORT
            consensusCount = shortVotes
        } else {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "No directional consensus (tied: $longVotes long, $shortVotes short from $totalProviders providers)",
                signalConfidence = symbolSignals.map { it.confidence }.average(),
                consideredDirection = SignalDirection.NEUTRAL,
            )
        }

        val consensusRatio = consensusCount.toDouble() / totalProviders
        if (consensusRatio < config.minConsensusRatio) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Consensus ${String.format("%.0f", consensusRatio * 100)}% below minimum ${String.format("%.0f", config.minConsensusRatio * 100)}%",
                signalConfidence = symbolSignals.map { it.confidence }.average(),
                consideredDirection = consensusDirection,
            )
        }

        // Confidence check: average signal-level confidence per agreeing provider
        val avgConfidence = providerVotes
            .filter { it.direction == consensusDirection }
            .map { it.avgSignalConfidence }
            .average()
            .takeIf { !it.isNaN() } ?: 0.0

        if (avgConfidence < config.minAverageConfidence) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Average confidence ${String.format("%.2f", avgConfidence)} below minimum ${config.minAverageConfidence}",
                signalConfidence = avgConfidence,
                consideredDirection = consensusDirection,
            )
        }

        // Build proposed decision for risk assessment
        val bestSignal = symbolSignals
            .filter { it.direction == consensusDirection }
            .maxByOrNull { it.confidence }!!

        val entryPrice = context.latestEvents
            .filterIsInstance<com.marketdump.core.model.MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }?.price ?: 0.0

        // Position-awareness gate (Phase 1a, ADR-003 §11.2):
        // Phase 1 does not emit CloseLong/CloseShort; symbols with an open
        // position return NoAction with the detected consensus direction so
        // reversal evidence is persisted for the future PositionManager.
        val existingPosition = context.openPositions.firstOrNull { it.symbol == symbol }
        if (existingPosition != null) {
            val reason = if (existingPosition.side == consensusDirection) {
                "Position already open for $symbol (same direction as consensus)"
            } else {
                "Position already open for $symbol with ${existingPosition.side} — consensus is $consensusDirection (reversal signal)"
            }
            // Prefer live price, fall back to the open position's mark/entry so
            // a valid hypothetical entry is always available for persistence.
            val recordedPrice = entryPrice.takeIf { it > 0 }
                ?: existingPosition.markPrice?.takeIf { it > 0 }
                ?: existingPosition.entryPrice.takeIf { it > 0 }
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = reason,
                signalConfidence = avgConfidence,
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = recordedPrice,
            )
        }

        // Calculate SL from max risk per trade (ADR-001 §9.1)
        // SL distance = entry * maxRiskPerTrade% / positionSize%
        val slPercent = config.maxRiskPerTradePercent / config.maxPositionSizePercent
        val stopLossPrice = when (consensusDirection) {
            SignalDirection.LONG -> entryPrice * (1.0 - slPercent)
            SignalDirection.SHORT -> entryPrice * (1.0 + slPercent)
            SignalDirection.NEUTRAL -> entryPrice
        }

        val proposed = ProposedDecision(
            symbol = symbol,
            direction = consensusDirection,
            rationale = buildRationale(symbolSignals, consensusDirection),
            entryPrice = entryPrice,
            stopLossPrice = stopLossPrice,
            targetPrice = null,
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
