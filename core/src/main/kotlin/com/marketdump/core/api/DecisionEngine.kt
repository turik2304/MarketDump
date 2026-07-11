package com.marketdump.core.api

import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingDecision
import kotlinx.serialization.Serializable

/**
 * Aggregates analysis and state into a single trading action (ADR-001 §8).
 */
interface DecisionEngine {
    suspend fun evaluate(context: DecisionContext): DecisionEngineResult
}

/**
 * Result of a decision evaluation. Covers trade, non-action, approval gate, and fallback block (ADR-001 §8.3, §10.1).
 */
@Serializable
sealed interface DecisionEngineResult {
    @Serializable
    data class Trade(
        val decision: TradingDecision,
        /** The direction resolution this decision came from — full journaling fidelity (v2). */
        val resolution: DirectionResolution? = null,
    ) : DecisionEngineResult

    @Serializable
    data class NoAction(
        val symbol: String,
        val reason: String,
        /**
         * Source-native conviction at rejection time. Nullable (v2): trend-sourced rejections
         * carry NO confidence — slope strength is persisted separately, never disguised as one.
         * Committee rejections keep their legacy non-null per-branch semantics.
         */
        val signalConfidence: Double? = null,
        val consideredDirection: SignalDirection? = null,
        val hypotheticalEntryPrice: Double? = null,
        /** Source-native strength of the considered direction (trend: |4h slope| %/candle); null for committee. */
        val directionStrength: Double? = null,
        /** The underlying resolution (may be Directional for downstream rejections) — journaling fidelity (v2). */
        val resolution: DirectionResolution? = null,
    ) : DecisionEngineResult

    @Serializable
    data class RequiresApproval(
        val decision: TradingDecision,
        val reason: String,
        val resolution: DirectionResolution? = null,
    ) : DecisionEngineResult

    @Serializable
    data class BlockedByFallback(
        val symbol: String,
        val trigger: FallbackTrigger,
        /** Non-null when a direction WAS resolved and then blocked — the journal must not lose it (v2). */
        val resolution: DirectionResolution? = null,
    ) : DecisionEngineResult
}
