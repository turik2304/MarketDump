package com.marketdump.bybit

import com.marketdump.bybit.client.BybitApiException
import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.execution.OrderLinkIdFactory
import com.marketdump.bybit.execution.PrivateAccountState
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.ExecutionResult
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.TradingDecision
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val logger = KotlinLogging.logger {}

/**
 * Trade execution adapter for Bybit exchange. Implements [TradeExecutor] from core.
 *
 * Handles order placement (market orders with full TP+SL), position closing,
 * and TP/SL modification via Bybit REST API v5.
 *
 * Key behaviors:
 * - Enforces leverage cap from [AppConfig.maxLeverage] before every order (aborts on failure)
 * - Validates order size/price against [InstrumentRegistry] specs
 * - Falls back to REST for positions/balance when WS state is not yet hydrated
 * - Generates trackable [OrderLinkIdFactory] IDs for every order
 *
 * Exit strategy (partial TP + trailing stop) is deferred to the strategy module (Phase 2).
 * Current behavior: full-position TP+SL set atomically with order creation.
 */
internal class BybitTradeExecutorImpl(
    private val restClient: BybitRestClient,
    private val instrumentRegistry: InstrumentRegistry,
    private val accountState: PrivateAccountState,
    private val config: AppConfig = AppConfig.DEFAULT,
) : TradeExecutor {

    override suspend fun openPosition(decision: TradingDecision): ExecutionResult {
        val startMs = System.currentTimeMillis()

        return when (decision) {
            is TradingDecision.OpenLong -> executeOpen(decision.symbol, BybitSide.BUY, decision.entryPrice, decision.stopLossPrice, decision.targetPrice, decision.positionSizePercent)
            is TradingDecision.OpenShort -> executeOpen(decision.symbol, BybitSide.SELL, decision.entryPrice, decision.stopLossPrice, decision.targetPrice, decision.positionSizePercent)
            is TradingDecision.CloseLong -> executeClose(decision.positionId, decision.symbol, BybitSide.SELL)
            is TradingDecision.CloseShort -> executeClose(decision.positionId, decision.symbol, BybitSide.BUY)
            is TradingDecision.Hold -> ExecutionResult(status = ExecutionStatus.REJECTED, message = "Hold decisions are not executable")
        }.let { result ->
            result.copy(latencyMs = System.currentTimeMillis() - startMs)
        }
    }

    override suspend fun closePosition(positionId: String, reason: String): ExecutionResult {
        logger.info { "Closing position $positionId: $reason" }
        val parts = positionId.split("_")
        if (parts.size < 2) return ExecutionResult(status = ExecutionStatus.FAILED, message = "Invalid positionId: $positionId")
        val symbol = parts[0]
        val closeSide = BybitSide.opposite(parts[1])
        return executeClose(positionId, symbol, closeSide)
    }

    override suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult {
        return try {
            val spec = instrumentRegistry.get(symbol)
            val rounded = spec?.roundPrice(price) ?: price
            restClient.setTradingStop(symbol = symbol, stopLoss = rounded.toString())
            ExecutionResult(status = ExecutionStatus.ACCEPTED, message = "SL set to $rounded")
        } catch (e: Exception) {
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    override suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult {
        return try {
            val spec = instrumentRegistry.get(symbol)
            val rounded = spec?.roundPrice(price) ?: price
            restClient.setTradingStop(symbol = symbol, takeProfit = rounded.toString())
            ExecutionResult(status = ExecutionStatus.ACCEPTED, message = "TP set to $rounded")
        } catch (e: Exception) {
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    override suspend fun getOpenPositions(): List<Position> {
        val local = accountState.getOpenPositions()
        if (local.isNotEmpty()) return local
        // REST fallback if WS state not yet hydrated
        return try {
            val exchange = restClient.getPositions()
            exchange.list
                .filter { (it.size.toDoubleOrNull() ?: 0.0) > 0 }
                .map { pos ->
                    accountState.syncFromExchange(pos)
                    accountState.getOpenPositions().find { it.positionId == "${pos.symbol}_${pos.side}" }
                }
                .filterNotNull()
        } catch (e: Exception) {
            logger.warn { "REST fallback for positions failed: ${e.message}" }
            emptyList()
        }
    }

    override suspend fun getBalance(): PortfolioBalance {
        val local = accountState.getBalance()
        if (local.totalEquityUsd > 0) return local
        // REST fallback
        return try {
            val wallet = restClient.getWalletBalance()
            val account = wallet.list.firstOrNull()
            if (account != null) {
                PortfolioBalance(
                    totalEquityUsd = account.totalEquity.toDoubleOrNull() ?: 0.0,
                    availableBalanceUsd = account.totalAvailableBalance.toDoubleOrNull() ?: 0.0,
                    unrealizedPnlUsd = account.totalPerpUPL.toDoubleOrNull() ?: 0.0,
                )
            } else local
        } catch (e: Exception) {
            logger.warn { "REST fallback for balance failed: ${e.message}" }
            local
        }
    }

    private suspend fun executeOpen(
        symbol: String,
        side: String,
        entryPrice: Double,
        stopLossPrice: Double,
        targetPrice: Double,
        positionSizePercent: Double,
    ): ExecutionResult {
        val spec = instrumentRegistry.get(symbol) ?: return ExecutionResult(
            status = ExecutionStatus.FAILED,
            message = "No instrument spec for $symbol"
        )

        val balance = getBalance()
        val positionValue = balance.totalEquityUsd * (positionSizePercent / 100.0)
        if (entryPrice <= 0) return ExecutionResult(status = ExecutionStatus.REJECTED, message = "Invalid entry price")
        val qty = spec.roundQty(positionValue / entryPrice)

        val errors = spec.validateOrder(qty, entryPrice)
        if (errors.isNotEmpty()) {
            return ExecutionResult(status = ExecutionStatus.REJECTED, message = errors.joinToString("; "))
        }

        // Enforce leverage cap — abort on failure
        try {
            val maxLev = config.maxLeverage.toString()
            restClient.setLeverage(symbol = symbol, buyLeverage = maxLev, sellLeverage = maxLev)
        } catch (e: BybitApiException) {
            if (e.code != 110043) { // 110043 = already at target leverage
                return ExecutionResult(status = ExecutionStatus.FAILED, message = "Leverage enforcement failed: ${e.message}")
            }
        } catch (e: Exception) {
            return ExecutionResult(status = ExecutionStatus.FAILED, message = "Leverage enforcement failed: ${e.message}")
        }

        val linkId = OrderLinkIdFactory.generate(symbol, if (side == BybitSide.BUY) "open" else "short")
        val roundedSl = spec.roundPrice(stopLossPrice)
        val roundedTp = spec.roundPrice(targetPrice)

        val body = buildJsonObject {
            put("category", "linear")
            put("symbol", symbol)
            put("side", side)
            put("orderType", "Market")
            put("qty", qty.toString())
            put("takeProfit", roundedTp.toString())
            put("stopLoss", roundedSl.toString())
            put("tpslMode", "Full")
            put("slTriggerBy", "MarkPrice")
            put("orderLinkId", linkId)
        }.toString()

        return try {
            val result = restClient.createOrder(body)
            logger.info { "Order created: ${result.orderId} ($linkId) for $symbol $side qty=$qty TP=$roundedTp SL=$roundedSl" }

            ExecutionResult(
                status = ExecutionStatus.ACCEPTED,
                orderId = result.orderId,
                message = linkId,
            )
        } catch (e: Exception) {
            logger.error(e) { "Failed to create order for $symbol" }
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    private suspend fun executeClose(positionId: String, symbol: String, closeSide: String): ExecutionResult {
        var position = accountState.getOpenPositions().find { it.positionId == positionId }

        // REST fallback if position not in local state
        if (position == null) {
            logger.warn { "Position $positionId not in local state, checking exchange" }
            try {
                val exchange = restClient.getPositions(symbol = symbol)
                val bybitPos = exchange.list.find { "${it.symbol}_${it.side}" == positionId }
                if (bybitPos != null) {
                    accountState.syncFromExchange(bybitPos)
                    position = accountState.getOpenPositions().find { it.positionId == positionId }
                }
            } catch (e: Exception) {
                logger.error { "REST fallback for close failed: ${e.message}" }
            }
        }

        if (position == null) {
            return ExecutionResult(status = ExecutionStatus.FAILED, message = "Position $positionId not found on exchange")
        }

        val linkId = OrderLinkIdFactory.generate(symbol, "close")

        val body = buildJsonObject {
            put("category", "linear")
            put("symbol", symbol)
            put("side", closeSide)
            put("orderType", "Market")
            put("qty", position.size.toString())
            put("reduceOnly", true)
            put("orderLinkId", linkId)
        }.toString()

        return try {
            val result = restClient.createOrder(body)
            logger.info { "Close order: ${result.orderId} ($linkId) for $symbol" }
            ExecutionResult(status = ExecutionStatus.ACCEPTED, orderId = result.orderId, message = linkId)
        } catch (e: Exception) {
            logger.error(e) { "Failed to close position $positionId" }
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }
}
