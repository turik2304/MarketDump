package com.marketdump.strategy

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
        consensusDirection: SignalDirection,
        avgConfidence: Double,
        recordedPrice: Double,
        consensusRatio: Double,
        triggeringSignalIds: List<String>,
    ): Outcome {
        if (!config.reversalEnabled) {
            return Outcome.Skip("reversal_disabled")
        }

        // Opposing-direction gate. Neutral consensus is treated as non-opposing —
        // ambiguity alone should not close a position.
        val opposes = when (existingPosition.side) {
            SignalDirection.LONG -> consensusDirection == SignalDirection.SHORT
            SignalDirection.SHORT -> consensusDirection == SignalDirection.LONG
            SignalDirection.NEUTRAL -> false
        }
        if (!opposes) {
            return Outcome.Skip("same_direction")
        }

        if (avgConfidence < config.reversalConfidenceThreshold) {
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
            val detail = "shadow_close: $symbol direction=$consensusDirection conf=${"%.2f".format(avgConfidence)}"
            return Outcome.Skip(detail)
        }

        val originalDecisionId = decisionRepo.findLatestOpenBySymbol(symbol)?.id ?: ""
        val closeDecision: TradingDecision = when (existingPosition.side) {
            SignalDirection.LONG -> TradingDecision.CloseLong(
                id = Uuid.random().toString(),
                timestamp = Clock.System.now(),
                symbol = symbol,
                rationale = "Reversal close: $consensusDirection consensus at ${"%.2f".format(avgConfidence)} confidence",
                consensusScore = consensusRatio,
                riskScore = 0.0,
                triggeringSignalIds = triggeringSignalIds,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                exitPrice = recordedPrice,
                originalDecisionId = originalDecisionId,
                positionId = existingPosition.positionId,
            )
            SignalDirection.SHORT -> TradingDecision.CloseShort(
                id = Uuid.random().toString(),
                timestamp = Clock.System.now(),
                symbol = symbol,
                rationale = "Reversal close: $consensusDirection consensus at ${"%.2f".format(avgConfidence)} confidence",
                consensusScore = consensusRatio,
                riskScore = 0.0,
                triggeringSignalIds = triggeringSignalIds,
                autonomyPhase = config.operatingPhase,
                tradingMode = config.tradingMode,
                exitPrice = recordedPrice,
                originalDecisionId = originalDecisionId,
                positionId = existingPosition.positionId,
            )
            SignalDirection.NEUTRAL -> return Outcome.Skip("same_direction")
        }
        return Outcome.Close(closeDecision)
    }
}
