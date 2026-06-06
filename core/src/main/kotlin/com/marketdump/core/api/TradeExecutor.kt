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

    /**
     * Open positions on the exchange. MUST THROW on a read failure (network/API error) — it must never
     * collapse a failed read to an empty list, because a false "flat" would let a safety-sensitive caller
     * open a position while one is already live (Bybit one-way mode → unintended averaging). Callers that
     * decide whether to OPEN MUST use [getOpenPositionsOrNull] and treat null as "unknown — skip", never flat.
     */
    suspend fun getOpenPositions(): List<Position>

    /**
     * Like [getOpenPositions] but distinguishes a FAILED read (returns null) from a confirmed-empty read
     * (returns an empty list). Outcome reconciliation uses this so a transient exchange/API failure is never
     * mistaken for "no open positions" — which would orphan-close still-open decisions. The default delegates
     * to [getOpenPositions] (cannot distinguish — fine for in-memory/test executors that don't fail).
     */
    suspend fun getOpenPositionsOrNull(): List<Position>? = getOpenPositions()

    suspend fun getBalance(): PortfolioBalance

    /**
     * Historical closed-position records used by outcome reconciliation (ADR Phase 2a).
     *
     * An empty list means "confirmed: no closed trade yet" (eventual consistency or unsupported source). A
     * read FAILURE (network/API error) must THROW so the caller can tell "no close" from "couldn't check"
     * and never fabricate an orphan outcome on a failed read.
     */
    suspend fun fetchClosedTrades(symbol: String, sinceMs: Long): List<ClosedTrade> = emptyList()
}
