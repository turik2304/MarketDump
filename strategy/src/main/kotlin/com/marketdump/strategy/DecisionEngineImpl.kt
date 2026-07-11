package com.marketdump.strategy

import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DecisionEngineResult
import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.strategy.direction.CommitteeDirectionSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * Evaluates a resolved direction and risk to produce trading decisions (ADR-001 §8).
 *
 * Pipeline (v2): [DirectionSource].resolve → held-position reversal / open fallback gates →
 * exit geometry → risk gate → decision. The direction-resolution step (v1: inline committee
 * consensus) is a swappable seam; everything below it is source-neutral and unchanged.
 * Expects orchestration (AI calls, context building) to happen BEFORE evaluate().
 */
internal class DecisionEngineImpl(
    private val riskManager: RiskManager,
    private val reversalGuard: ReversalGuard,
    private val config: AppConfig,
    modelPerformanceRepo: ModelPerformanceRepository,
    // C.P0: volatility-adaptive exits. Constructor-defaulted so existing tests/DI keep compiling.
    private val atrExitPlanner: AtrExitPlanner = AtrExitPlanner(config),
    // v2 seam: defaults to the extracted v1 committee so every existing call site/DI keeps the
    // exact legacy behavior; StrategyModule injects the configured source explicitly.
    private val directionSource: DirectionSource = CommitteeDirectionSource(config, modelPerformanceRepo),
) : DecisionEngine {

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun evaluate(context: DecisionContext): DecisionEngineResult {
        val symbol = context.symbol

        // Fallback check is per-direction (ADR-005 §4.7). The held-position branch below makes
        // its own CLOSE-direction check; flat symbols get the OPEN check at the entry-emission
        // point. We intentionally do NOT gate at the top of evaluate() — that would block closes
        // during TRADING_HALTED.

        // v2 seam: the source owns dedup/votes/gates (committee) or slope/floor (trend) and
        // reports a rejection as NoDirection with the source-native reason + score. A matching
        // pre-resolved value (trend single-resolve pass-through) is honored so journaling and
        // trading share ONE resolution; a kind mismatch is ignored defensively.
        val preResolved = context.preResolvedDirection?.takeIf { it.source == directionSource.kind }
        val resolution = when (val r = preResolved ?: directionSource.resolve(context)) {
            is DirectionResolution.NoDirection -> return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = r.reason,
                signalConfidence = r.score,
                consideredDirection = r.consideredDirection,
                hypotheticalEntryPrice = r.hypotheticalEntryPrice,
                directionStrength = r.directionStrength,
                resolution = r,
            )
            is DirectionResolution.Directional -> r
        }
        val direction = resolution.direction
        // Source-aware persistence split: signal_confidence is a COMMITTEE measurement; the
        // trend source's native score (|slope|) persists ONLY as directionStrength. Every
        // downstream rejection branch below must use this pair, never resolution.score raw.
        val persistedConfidence: Double? = if (resolution.source == DirectionSourceKind.COMMITTEE) resolution.score else null
        val persistedStrength: Double? = if (resolution.source == DirectionSourceKind.TREND) resolution.score else null

        // Latest price for this symbol — the would-be entry for exit geometry and reversal
        // recording. (The source computed its own copy for gate-rejection rows; both read the
        // same latest PriceUpdate, so they cannot disagree.)
        val entryPrice = context.latestEvents
            .filterIsInstance<com.marketdump.core.model.MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }?.price ?: 0.0

        // Position-awareness gate (ADR-005): delegate to ReversalGuard. The Guard
        // returns either a Close decision (source reversal bar + persistence met) or a Skip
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
                resolution = resolution,
                recordedPrice = recordedPrice,
                sourceCycleId = context.cycleId,
            )
            return when (outcome) {
                is ReversalGuard.Outcome.Close -> {
                    // Directional fallback gate (ADR-005 §4.7). The AI_PROVIDERS_UNAVAILABLE
                    // sentinel below is committee-shaped: in trend mode a block-with-no-visible-
                    // fallback (a snapshot race) would mislabel the trigger — a known, pre-existing
                    // reporting inaccuracy only; the block itself is always honored.
                    if (!riskManager.isTradingAllowed(symbol, TradeAction.CLOSE)) {
                        val trigger = riskManager.activeFallbackStates().firstOrNull()?.trigger
                            ?: FallbackTrigger.AI_PROVIDERS_UNAVAILABLE
                        return DecisionEngineResult.BlockedByFallback(symbol, trigger, resolution)
                    }
                    // Supervised-live approval gate (ADR-005 §4.6)
                    if (config.operatingPhase == OperatingPhase.SUPERVISED_LIVE) {
                        return DecisionEngineResult.RequiresApproval(
                            outcome.decision,
                            "Reversal close requires operator approval in supervised-live mode",
                            resolution,
                        )
                    }
                    logger.info {
                        "Reversal close $symbol: ${existingPosition.side} → $direction " +
                            "(source ${resolution.source}" +
                            (resolution.consensusRatio?.let { ", ratio ${String.format("%.0f", it * 100)}%" } ?: "") +
                            ", score ${String.format("%.2f", resolution.score)})"
                    }
                    DecisionEngineResult.Trade(outcome.decision, resolution)
                }
                is ReversalGuard.Outcome.Skip -> DecisionEngineResult.NoAction(
                    symbol = symbol,
                    reason = outcome.reason,
                    signalConfidence = persistedConfidence,
                    consideredDirection = direction,
                    hypotheticalEntryPrice = recordedPrice.takeIf { it > 0 },
                    directionStrength = persistedStrength,
                    resolution = resolution,
                )
            }
        }

        // Open-direction fallback gate (ADR-005 §4.7). Runs only on the flat-symbol
        // path so that TRADING_HALTED / FROZEN_POLICY do not also kill closes above.
        if (!riskManager.isTradingAllowed(symbol, TradeAction.OPEN)) {
            val trigger = riskManager.activeFallbackStates().firstOrNull()?.trigger
                ?: FallbackTrigger.AI_PROVIDERS_UNAVAILABLE
            return DecisionEngineResult.BlockedByFallback(symbol, trigger, resolution)
        }

        // Exit geometry (SL + optional TP override).
        // Fixed path (ADR-001 §9.1): SL distance = entry * maxRiskPerTrade% / positionSize% (~20%), TP +3%.
        // C.P0 (flag-gated): when exitAtrEnabled, derive volatility-adaptive SL/TP from candle ATR instead.
        val fixedSlPercent = config.maxRiskPerTradePercent / config.maxPositionSizePercent
        val fixedStopLossPrice = when (direction) {
            SignalDirection.LONG -> entryPrice * (1.0 - fixedSlPercent)
            SignalDirection.SHORT -> entryPrice * (1.0 + fixedSlPercent)
            SignalDirection.NEUTRAL -> entryPrice
        }

        val stopLossPrice: Double
        val targetPriceOverride: Double?
        if (config.exitAtrEnabled) {
            when (val exit = atrExitPlanner.plan(direction, entryPrice, context.marketSnapshot)) {
                is AtrExitPlanner.Result.Plan -> {
                    stopLossPrice = exit.stopLossPrice
                    targetPriceOverride = exit.targetPrice
                    logger.info {
                        "ATR exit $symbol $direction: stop=${String.format("%.2f", exit.stopPercent)}% " +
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
                            signalConfidence = persistedConfidence,
                            consideredDirection = direction,
                            hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
                            directionStrength = persistedStrength,
                            resolution = resolution,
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
            direction = direction,
            rationale = resolution.rationale,
            entryPrice = entryPrice,
            stopLossPrice = stopLossPrice,
            targetPrice = targetPriceOverride,
            requestedPositionSizePercent = config.maxPositionSizePercent,
            timeHorizon = resolution.timeHorizon,
            triggeredRules = resolution.ruleIds,
            confidenceBasis = context.analysisResults.associate { it.modelId to it.confidenceScore },
        )

        // Risk assessment
        val risk = riskManager.assess(proposed, context.portfolioBalance, context.openPositions)

        if (!risk.approved) {
            return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Risk assessment blocked: ${risk.blockingRules.joinToString("; ")}",
                signalConfidence = persistedConfidence,
                consideredDirection = direction,
                hypotheticalEntryPrice = proposed.entryPrice,
                directionStrength = persistedStrength,
                resolution = resolution,
            )
        }

        // Build trading decision
        val decisionId = Uuid.random().toString()
        val now = Clock.System.now()
        val positionSize = risk.recommendedPositionSizePercent ?: config.maxPositionSizePercent

        val decision: TradingDecision = when (direction) {
            SignalDirection.LONG -> TradingDecision.OpenLong(
                id = decisionId,
                timestamp = now,
                symbol = symbol,
                rationale = proposed.rationale,
                consensusScore = resolution.consensusRatio,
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
                directionSource = resolution.source,
                executionMode = config.executionMode,
                directionEvidence = resolution.evidence,
            )
            SignalDirection.SHORT -> TradingDecision.OpenShort(
                id = decisionId,
                timestamp = now,
                symbol = symbol,
                rationale = proposed.rationale,
                consensusScore = resolution.consensusRatio,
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
                directionSource = resolution.source,
                executionMode = config.executionMode,
                directionEvidence = resolution.evidence,
            )
            // Unreachable: DirectionResolution.Directional never carries NEUTRAL (contract);
            // kept as a defensive branch so an impossible state degrades to NoAction, not a crash.
            SignalDirection.NEUTRAL -> return DecisionEngineResult.NoAction(
                symbol = symbol,
                reason = "Neutral consensus",
                signalConfidence = persistedConfidence,
                directionStrength = persistedStrength,
                resolution = resolution,
            )
        }

        // Manual approval gate for supervised live mode
        if (risk.requiresManualApproval) {
            return DecisionEngineResult.RequiresApproval(decision, "Position size exceeds manual approval threshold", resolution)
        }

        logger.info {
            "Decision: ${direction.name} $symbol (source: ${resolution.source}" +
                (resolution.consensusRatio?.let { ", ratio: ${String.format("%.0f", it * 100)}%" } ?: "") +
                ", score: ${String.format("%.2f", resolution.score)})"
        }
        return DecisionEngineResult.Trade(decision, resolution)
    }
}
