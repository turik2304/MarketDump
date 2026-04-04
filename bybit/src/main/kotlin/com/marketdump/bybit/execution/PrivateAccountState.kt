package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitPositionItem
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.client.WsExecutionData
import com.marketdump.bybit.client.WsPositionData
import com.marketdump.bybit.client.WsWalletData
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

internal data class PendingExitPlan(
    val orderLinkId: String,
    val symbol: String,
    val totalQty: Double,
    val entryPrice: Double,
    val targetPrice: Double,
    val stopLossPrice: Double,
    val createdAt: Long = System.currentTimeMillis(),
)

private const val PENDING_EXIT_EXPIRY_MS = 300_000L

internal class PrivateAccountState {

    private val mutex = Mutex()
    private val positions = mutableMapOf<String, Position>()
    private var balance: PortfolioBalance = PortfolioBalance(0.0, 0.0)
    private val recentExecutions = mutableListOf<WsExecutionData>()
    private val pendingExitPlans = mutableMapOf<String, PendingExitPlan>()

    suspend fun updatePosition(data: WsPositionData) = mutex.withLock {
        val key = "${data.symbol}_${data.side}"
        val size = data.size.toDoubleOrNull() ?: 0.0
        if (size == 0.0) {
            positions.remove(key)
        } else {
            positions[key] = Position(
                symbol = data.symbol,
                side = BybitSide.toDirection(data.side),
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

    suspend fun updateWallet(data: WsWalletData) = mutex.withLock {
        balance = PortfolioBalance(
            totalEquityUsd = data.totalEquity.toDoubleOrNull() ?: 0.0,
            availableBalanceUsd = data.totalAvailableBalance.toDoubleOrNull() ?: 0.0,
            unrealizedPnlUsd = data.totalPerpUPL.toDoubleOrNull() ?: 0.0,
        )
    }

    suspend fun recordExecution(data: WsExecutionData) = mutex.withLock {
        recentExecutions.add(data)
        if (recentExecutions.size > 100) {
            recentExecutions.removeAt(0)
        }
    }

    suspend fun syncFromExchange(bybitPos: BybitPositionItem) = mutex.withLock {
        val key = "${bybitPos.symbol}_${bybitPos.side}"
        val size = bybitPos.size.toDoubleOrNull() ?: return@withLock
        if (size == 0.0) {
            positions.remove(key)
        } else {
            positions[key] = Position(
                symbol = bybitPos.symbol,
                side = BybitSide.toDirection(bybitPos.side),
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

    suspend fun removeStalePositions(exchangeKeys: Set<String>) = mutex.withLock {
        positions.keys.retainAll(exchangeKeys)
    }

    suspend fun registerPendingExit(plan: PendingExitPlan) = mutex.withLock {
        pendingExitPlans[plan.orderLinkId] = plan
    }

    suspend fun consumePendingExit(orderLinkId: String): PendingExitPlan? = mutex.withLock {
        pendingExitPlans.remove(orderLinkId)
    }

    suspend fun cleanupExpiredExits() = mutex.withLock {
        val now = System.currentTimeMillis()
        pendingExitPlans.entries.removeIf { now - it.value.createdAt > PENDING_EXIT_EXPIRY_MS }
    }

    suspend fun getOpenPositions(): List<Position> = mutex.withLock { positions.values.toList() }

    suspend fun getBalance(): PortfolioBalance = mutex.withLock { balance }

    suspend fun findExecution(orderId: String): WsExecutionData? = mutex.withLock {
        recentExecutions.lastOrNull { it.orderId == orderId }
    }
}
