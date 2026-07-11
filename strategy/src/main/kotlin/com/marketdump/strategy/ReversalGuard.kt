package com.marketdump.strategy

import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.Position
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingDecision
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * Detects reversal conditions on held positions and emits Close decisions (ADR-005).
 *
 * Pure decision logic — does not persist. DecisionEngineImpl delegates here for the
 * held-position branch, then routes Close outcomes through the standard Trade path
 * so persistence and execution reuse the existing pipeline.
 *
 * v2: consumes the source-neutral [DirectionResolution.Directional]. The reversal bar is
 * SOURCE-OWNED via [DirectionResolution.Directional.reversalEligible] (committee: its
 * confidence threshold; trend: its slope floor) — slope magnitudes are never compared
 * against the committee's confidence threshold.
 *
 * Phase 1b: multi-cycle persistence (`reversalConfirmationCycles > 1`) is not
 * implemented. Config values >1 are coerced to 1 with a one-time warning log.
 */
internal class ReversalGuard(
    private val config: AppConfig,
    private val decisionRepo: DecisionRepository,
) {

    sealed interface Outcome {
        data class Close(val decision: TradingDecision) : Outcome
        data class Skip(val reason: String) : Outcome
    }

    private val multiCycleWarned = AtomicBoolean(false)

    @OptIn(ExperimentalUuidApi::class)
    suspend fun evaluate(
        symbol: String,
        existingPosition: Position,
        resolution: DirectionResolution.Directional,
        recordedPrice: Double,
        sourceCycleId: String? = null,
    ): Outcome {
        if (!config.reversalEnabled) {
            return Outcome.Skip("reversal_disabled")
        }

        val resolvedDirection = resolution.direction

        // Opposing-direction gate. A non-directional read never reaches here (the engine maps
        // NoDirection to NoAction before the held-position branch) — ambiguity alone
        // should not close a position.
        val opposes = when (existingPosition.side) {
            SignalDirection.LONG -> resolvedDirection == SignalDirection.SHORT
            SignalDirection.SHORT -> resolvedDirection == SignalDirection.LONG
            SignalDirection.NEUTRAL -> false
        }
        if (!opposes) {
            return Outcome.Skip("same_direction")
        }

        // Source-owned reversal bar. Reason string kept stable ("below_confidence_threshold")
        // for non_actions analytics continuity — it reads as "below the source's conviction
        // threshold" (committee: confidence; trend: slope floor).
        if (!resolution.reversalEligible) {
            return Outcome.Skip("below_confidence_threshold")
        }

        // Phase 1b supports N=1 only. Log once on first evaluation if operator
        // configured a higher value; behavior falls back to N=1.
        if (config.reversalConfirmationCycles > 1 && multiCycleWarned.compareAndSet(false, true)) {
            logger.warn {
                "reversalConfirmationCycles=${config.reversalConfirmationCycles} is not yet implemented " +
                    "(Phase 1b ships N=1 only); treating as 1. Multi-cycle persistence arrives in Phase 1c."
            }
        }

        if (config.reversalShadowMode) {
            val detail = "shadow_close: $symbol direction=$resolvedDirection conf=${"%.2f".format(resolution.score)}"
            return Outcome.Skip(detail)
        }

        val originalDecisionId = decisionRepo.findLatestOpenBySymbol(symbol)?.id ?: ""
        val closeDecision: TradingDecision = when (existingPosition.side) {
            SignalDirection.LONG -> TradingDecision.CloseLong(
                id = Uuid.random().toString(),
                timestamp = Clock.System.now(),
                symbol = symbol,
                rationale = "Reversal close: $resolvedDirection ${resolution.source} at ${"%.2f".format(resolution.score)} score",
                consensusScore = resolution.consensusRatio,
                riskScore = 0.0,
                triggeringSignalIds = resolution.ruleIds,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                exitPrice = recordedPrice,
                originalDecisionId = originalDecisionId,
                positionId = existingPosition.positionId,
                directionSource = resolution.source,
                executionMode = config.executionMode,
                directionEvidence = resolution.evidence,
                sourceCycleId = sourceCycleId,
            )
            SignalDirection.SHORT -> TradingDecision.CloseShort(
                id = Uuid.random().toString(),
                timestamp = Clock.System.now(),
                symbol = symbol,
                rationale = "Reversal close: $resolvedDirection ${resolution.source} at ${"%.2f".format(resolution.score)} score",
                consensusScore = resolution.consensusRatio,
                riskScore = 0.0,
                triggeringSignalIds = resolution.ruleIds,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                exitPrice = recordedPrice,
                originalDecisionId = originalDecisionId,
                positionId = existingPosition.positionId,
                directionSource = resolution.source,
                executionMode = config.executionMode,
                directionEvidence = resolution.evidence,
                sourceCycleId = sourceCycleId,
            )
            SignalDirection.NEUTRAL -> return Outcome.Skip("same_direction")
        }
        return Outcome.Close(closeDecision)
    }
}
