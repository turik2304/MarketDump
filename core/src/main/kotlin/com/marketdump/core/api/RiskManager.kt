package com.marketdump.core.api

import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment

/**
 * Applies hard risk rules before and after trade execution.
 */
interface RiskManager {
    suspend fun assess(
        decision: ProposedDecision,
        portfolioBalance: PortfolioBalance,
        openPositions: List<Position>,
    ): RiskAssessment

    suspend fun recordOutcome(outcome: DecisionOutcome)

    suspend fun isTradingAllowed(symbol: String): Boolean
}
