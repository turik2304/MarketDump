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
    data class Trade(val decision: TradingDecision) : DecisionEngineResult

    @Serializable
    data class NoAction(
        val symbol: String,
        val reason: String,
        val signalConfidence: Double,
        val consideredDirection: SignalDirection? = null,
        val hypotheticalEntryPrice: Double? = null,
    ) : DecisionEngineResult

    @Serializable
    data class RequiresApproval(
        val decision: TradingDecision,
        val reason: String,
    ) : DecisionEngineResult

    @Serializable
    data class BlockedByFallback(
        val symbol: String,
        val trigger: FallbackTrigger,
    ) : DecisionEngineResult
}
