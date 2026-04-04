package com.marketdump.core.api

import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment

/**
 * Applies hard risk rules, manages fallback state, and gates trade execution (ADR-001 §9, §10.2).
 */
interface RiskManager {
    suspend fun assess(
        decision: ProposedDecision,
        portfolioBalance: PortfolioBalance,
        openPositions: List<Position>,
    ): RiskAssessment

    suspend fun recordOutcome(outcome: DecisionOutcome)

    suspend fun isTradingAllowed(symbol: String): Boolean

    suspend fun activateFallback(mode: FallbackMode, trigger: FallbackTrigger, durationMs: Long? = null)

    suspend fun deactivateFallback(mode: FallbackMode)

    suspend fun currentFallbackState(): FallbackState

    suspend fun activeFallbacks(): List<FallbackTrigger>

    suspend fun isEligibleAsset(symbol: String): Boolean

    suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double

    suspend fun isInCooldown(symbol: String): Boolean
}
