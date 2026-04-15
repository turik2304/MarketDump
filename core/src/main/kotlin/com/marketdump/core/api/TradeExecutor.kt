package com.marketdump.core.api

import com.marketdump.core.model.ClosedTrade
import com.marketdump.core.model.ExecutionResult
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.TradingDecision

/**
 * Execution boundary for live or paper trading.
 */
interface TradeExecutor {
    suspend fun openPosition(decision: TradingDecision): ExecutionResult

    suspend fun closePosition(positionId: String, reason: String): ExecutionResult

    suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult

    suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult

    suspend fun getOpenPositions(): List<Position>

    suspend fun getBalance(): PortfolioBalance

    /**
     * Historical closed-position records used by outcome reconciliation (ADR Phase 2a).
     *
     * Implementations may return an empty list when the exchange hasn't yet reflected
     * a recent close (eventual consistency) or when the data source isn't supported.
     */
    suspend fun fetchClosedTrades(symbol: String, sinceMs: Long): List<ClosedTrade> = emptyList()
}
