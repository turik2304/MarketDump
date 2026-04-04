package com.marketdump.core.api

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
}
