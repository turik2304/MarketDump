package com.marketdump.bybit

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.execution.ExitStrategyPlanner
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

internal class BybitTradeExecutorImpl(
    private val restClient: BybitRestClient,
    private val instrumentRegistry: InstrumentRegistry,
    private val accountState: PrivateAccountState,
    private val exitPlanner: ExitStrategyPlanner,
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

    override suspend fun getOpenPositions(): List<Position> = accountState.getOpenPositions()

    override suspend fun getBalance(): PortfolioBalance = accountState.getBalance()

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

        val balance = accountState.getBalance()
        val positionValue = balance.totalEquityUsd * (positionSizePercent / 100.0)
        val qty = spec.roundQty(positionValue / entryPrice)

        val errors = spec.validateOrder(qty, entryPrice)
        if (errors.isNotEmpty()) {
            return ExecutionResult(status = ExecutionStatus.REJECTED, message = errors.joinToString("; "))
        }

        // Enforce leverage cap (ADR-003) — abort if it fails
        try {
            val maxLev = config.maxLeverage.toString()
            restClient.setLeverage(symbol = symbol, buyLeverage = maxLev, sellLeverage = maxLev)
        } catch (e: com.marketdump.bybit.client.BybitApiException) {
            // Code 110043 = "Set leverage not modified" (already at target) — safe to continue
            if (e.code != 110043) {
                logger.error { "Failed to enforce leverage cap for $symbol: ${e.message}" }
                return ExecutionResult(status = ExecutionStatus.FAILED, message = "Leverage cap enforcement failed: ${e.message}")
            }
        } catch (e: Exception) {
            logger.error { "Failed to enforce leverage cap for $symbol: ${e.message}" }
            return ExecutionResult(status = ExecutionStatus.FAILED, message = "Leverage cap enforcement failed: ${e.message}")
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
            put("stopLoss", roundedSl.toString())
            put("slTriggerBy", "MarkPrice")
            put("orderLinkId", linkId)
        }.toString()

        return try {
            val result = restClient.createOrder(body)
            logger.info { "Order created: ${result.orderId} ($linkId) for $symbol $side qty=$qty" }

            // Apply partial exit strategy after order fills
            exitPlanner.applyPartialExit(symbol, qty, entryPrice, targetPrice, stopLossPrice)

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
        val position = accountState.getOpenPositions().find { it.positionId == positionId }
            ?: return ExecutionResult(status = ExecutionStatus.FAILED, message = "Position $positionId not found")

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
            logger.info { "Close order created: ${result.orderId} ($linkId) for $symbol" }
            ExecutionResult(status = ExecutionStatus.ACCEPTED, orderId = result.orderId, message = linkId)
        } catch (e: Exception) {
            logger.error(e) { "Failed to close position $positionId" }
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }
}
