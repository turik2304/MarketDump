package com.marketdump.core.api

import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.TradingDecision

/**
 * Aggregates analysis and state into a single trading action.
 */
interface DecisionEngine {
    suspend fun evaluate(context: DecisionContext): TradingDecision?
}
