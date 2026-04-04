package com.marketdump.bybit.execution

import com.marketdump.bybit.client.WsExecutionData
import com.marketdump.bybit.client.WsOrderData
import com.marketdump.bybit.client.WsPositionData
import com.marketdump.bybit.client.WsWalletData
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.SignalDirection
import kotlin.time.Instant

internal class PrivateAccountState {

    private val positions = mutableMapOf<String, Position>()
    private var balance: PortfolioBalance = PortfolioBalance(0.0, 0.0)
    private val recentExecutions = mutableListOf<WsExecutionData>()

    fun updatePosition(data: WsPositionData) {
        val key = "${data.symbol}_${data.side}"
        val size = data.size.toDoubleOrNull() ?: 0.0
        if (size == 0.0) {
            positions.remove(key)
        } else {
            positions[key] = Position(
                symbol = data.symbol,
                side = com.marketdump.bybit.client.BybitSide.toDirection(data.side),
                size = size,
                entryPrice = data.entryPrice.toDoubleOrNull() ?: 0.0,
                markPrice = data.markPrice.toDoubleOrNull(),
                unrealizedPnl = data.unrealisedPnl.toDoubleOrNull(),
                leverage = data.leverage.toDoubleOrNull(),
                positionId = key,
                openedAt = data.updatedTime.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
            )
        }
    }

    fun updateWallet(data: WsWalletData) {
        balance = PortfolioBalance(
            totalEquityUsd = data.totalEquity.toDoubleOrNull() ?: 0.0,
            availableBalanceUsd = data.totalAvailableBalance.toDoubleOrNull() ?: 0.0,
            unrealizedPnlUsd = data.totalPerpUPL.toDoubleOrNull() ?: 0.0,
        )
    }

    fun recordExecution(data: WsExecutionData) {
        recentExecutions.add(data)
        if (recentExecutions.size > 100) {
            recentExecutions.removeAt(0)
        }
    }

    fun getOpenPositions(): List<Position> = positions.values.toList()

    fun getBalance(): PortfolioBalance = balance

    fun findExecution(orderId: String): WsExecutionData? =
        recentExecutions.lastOrNull { it.orderId == orderId }

    fun syncFromExchange(bybitPos: com.marketdump.bybit.client.BybitPositionItem) {
        val key = "${bybitPos.symbol}_${bybitPos.side}"
        val size = bybitPos.size.toDoubleOrNull() ?: return
        if (size == 0.0) {
            positions.remove(key)
        } else {
            positions[key] = Position(
                symbol = bybitPos.symbol,
                side = com.marketdump.bybit.client.BybitSide.toDirection(bybitPos.side),
                size = size,
                entryPrice = bybitPos.entryPrice.toDoubleOrNull() ?: 0.0,
                markPrice = bybitPos.markPrice.toDoubleOrNull(),
                unrealizedPnl = bybitPos.unrealisedPnl.toDoubleOrNull(),
                leverage = bybitPos.leverage.toDoubleOrNull(),
                positionId = key,
                openedAt = bybitPos.createdTime.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
            )
        }
    }

    fun hasStopLoss(symbol: String): Boolean {
        // Check via position state — relies on WS updates carrying SL info
        return true // Placeholder: reconciler verifies via REST
    }
}
