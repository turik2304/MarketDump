package com.marketdump.bybit

import com.marketdump.bybit.client.BybitApiException
import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.execution.OrderLinkIdFactory
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.rethrowIfCancellation
import com.marketdump.core.model.ClosedTrade
import com.marketdump.core.model.ExecutionResult
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.TradingDecision
import io.github.oshai.kotlinlogging.KotlinLogging
import java.math.RoundingMode
import kotlin.time.Instant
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
 * - Uses REST as source of truth for positions and balance (no WS state dependency)
 * - Generates trackable [OrderLinkIdFactory] IDs for every order
 *
 * Exit strategy (partial TP + trailing stop) is deferred to the strategy module (Phase 2).
 * Current behavior: full-position TP+SL set atomically with order creation.
 */
internal class BybitTradeExecutorImpl(
    private val restClient: BybitRestClient,
    private val instrumentRegistry: InstrumentRegistry,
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
            val rounded = spec?.formatPrice(price) ?: price.toString()
            restClient.setTradingStop(symbol = symbol, stopLoss = rounded)
            ExecutionResult(status = ExecutionStatus.ACCEPTED, message = "SL set to $rounded")
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    override suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult {
        return try {
            val spec = instrumentRegistry.get(symbol)
            val rounded = spec?.formatPrice(price) ?: price.toString()
            restClient.setTradingStop(symbol = symbol, takeProfit = rounded)
            ExecutionResult(status = ExecutionStatus.ACCEPTED, message = "TP set to $rounded")
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    override suspend fun getOpenPositions(): List<Position> =
        // THROW on a failed exchange read (do NOT collapse to emptyList): a silent "flat" would let a
        // safety-sensitive caller open while a position is already live (Bybit one-way → unintended averaging).
        // Callers needing to distinguish "couldn't read" from "confirmed flat" use getOpenPositionsOrNull().
        getOpenPositionsOrNull() ?: error("open-positions read failed (exchange/REST error)")

    override suspend fun getOpenPositionsOrNull(): List<Position>? {
        return try {
            val exchange = restClient.getPositions()
            exchange.list
                .filter { (it.size.toDoubleOrNull() ?: 0.0) > 0 }
                .map { pos ->
                    Position(
                        symbol = pos.symbol,
                        side = BybitSide.toDirection(pos.side),
                        size = pos.size.toDoubleOrNull() ?: 0.0,
                        entryPrice = pos.entryPrice.toDoubleOrNull() ?: 0.0,
                        markPrice = pos.markPrice.toDoubleOrNull(),
                        unrealizedPnl = pos.unrealisedPnl.toDoubleOrNull(),
                        leverage = pos.leverage.toDoubleOrNull(),
                        positionId = "${pos.symbol}_${pos.side}",
                        openedAt = pos.createdTime.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
                    )
                }
        } catch (e: Exception) {
            rethrowIfCancellation(e) // cooperative cancellation must propagate, never be swallowed as a "failed read"
            // null (not empty) so outcome reconciliation can tell a failed read from a confirmed-flat account.
            logger.warn { "Failed to fetch positions via REST: ${e.message}" }
            null
        }
    }

    override suspend fun getBalance(): PortfolioBalance {
        return try {
            val wallet = restClient.getWalletBalance()
            val account = wallet.list.firstOrNull()
            if (account != null) {
                PortfolioBalance(
                    totalEquityUsd = account.totalEquity.toDoubleOrNull() ?: 0.0,
                    availableBalanceUsd = account.totalAvailableBalance.toDoubleOrNull() ?: 0.0,
                    unrealizedPnlUsd = account.totalPerpUPL.toDoubleOrNull() ?: 0.0,
                )
            } else PortfolioBalance(0.0, 0.0)
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            logger.warn { "Failed to fetch balance via REST: ${e.message}" }
            PortfolioBalance(0.0, 0.0)
        }
    }

    override suspend fun fetchClosedTrades(symbol: String, sinceMs: Long): List<ClosedTrade> {
        // A network/API failure THROWS so outcome reconciliation can distinguish "couldn't check" from "no
        // close" and never fabricate an orphan outcome on a failed read. Empty = confirmed: no closed trade.
        val result = restClient.getClosedPnl(symbol = symbol, startTime = sinceMs, limit = 50)
        // Diagnostic: closed-pnl `side` is the CLOSING-order side (a short closes by BUYING → "Buy"), which is
        // exactly why outcome matching must NOT gate on it. Log the raw rows so any capture mismatch is debuggable.
        if (result.list.isNotEmpty()) {
            logger.info {
                "closed-pnl[$symbol] fetched ${result.list.size} row(s): " +
                    result.list.joinToString {
                        "side=${it.side},created=${it.createdTime},updated=${it.updatedTime}," +
                            "pnl=${it.closedPnl},size=${it.closedSize},orderId=${it.orderId}"
                    }
            }
        }
        return result.list.mapNotNull { item ->
            val closedPnl = item.closedPnl.toDoubleOrNull() ?: return@mapNotNull null
            val avgEntry = item.avgEntryPrice.toDoubleOrNull() ?: return@mapNotNull null
            val avgExit = item.avgExitPrice.toDoubleOrNull() ?: return@mapNotNull null
            val closedSize = item.closedSize.toDoubleOrNull() ?: return@mapNotNull null
            val createdMs = item.createdTime.toLongOrNull() ?: return@mapNotNull null
            val updatedMs = item.updatedTime.toLongOrNull() ?: return@mapNotNull null
            ClosedTrade(
                symbol = item.symbol,
                side = BybitSide.toDirection(item.side),
                avgEntryPrice = avgEntry,
                avgExitPrice = avgExit,
                closedSize = closedSize,
                closedPnlUsd = closedPnl,
                createdTime = Instant.fromEpochMilliseconds(createdMs),
                updatedTime = Instant.fromEpochMilliseconds(updatedMs),
                execType = item.execType,
                // v5 /v5/position/closed-pnl does not return orderLinkId.
                orderLinkId = null,
                // orderId IS returned (the closing order) — used only as a stable de-dupe key in the reconciler.
                orderId = item.orderId,
            )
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
        val positionValue = balance.availableBalanceUsd * (positionSizePercent / 100.0)
        if (entryPrice <= 0) return ExecutionResult(status = ExecutionStatus.REJECTED, message = "Invalid entry price")
        val qtyStr = spec.formatQty(positionValue / entryPrice)
        val qty = qtyStr.toDouble()

        // Market order: no limit price is sent, so validate qty bounds/step only (not the raw entry price).
        val errors = spec.validateOrder(qty)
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
            rethrowIfCancellation(e)
            return ExecutionResult(status = ExecutionStatus.FAILED, message = "Leverage enforcement failed: ${e.message}")
        }

        val linkId = OrderLinkIdFactory.generate(symbol, if (side == BybitSide.BUY) "open" else "short")
        // Round TP/SL AWAY from entry so nearest-tick rounding can't flip a trigger onto the wrong
        // side of the market (Bybit rejects e.g. a short TP that rounds up to/above entry).
        val isLong = side == BybitSide.BUY
        val tpStr = spec.formatPrice(targetPrice, if (isLong) RoundingMode.CEILING else RoundingMode.FLOOR)
        val slStr = spec.formatPrice(stopLossPrice, if (isLong) RoundingMode.FLOOR else RoundingMode.CEILING)

        val body = buildJsonObject {
            put("category", "linear")
            put("symbol", symbol)
            put("side", side)
            put("orderType", "Market")
            put("qty", qtyStr)
            put("takeProfit", tpStr)
            put("stopLoss", slStr)
            put("tpslMode", "Full")
            put("slTriggerBy", "MarkPrice")
            put("orderLinkId", linkId)
        }.toString()

        return try {
            val result = restClient.createOrder(body)
            logger.info { "Order created: ${result.orderId} ($linkId) for $symbol $side qty=$qtyStr TP=$tpStr SL=$slStr" }

            ExecutionResult(
                status = ExecutionStatus.ACCEPTED,
                orderId = result.orderId,
                message = linkId,
            )
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            logger.error(e) { "Failed to create order for $symbol" }
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }

    private suspend fun executeClose(positionId: String, symbol: String, closeSide: String): ExecutionResult {
        // Always use REST to find position size (source of truth)
        val position = try {
            val exchange = restClient.getPositions(symbol = symbol)
            exchange.list.find { "${it.symbol}_${it.side}" == positionId }
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            logger.error { "Failed to fetch position for close: ${e.message}" }
            null
        }

        if (position == null || (position.size.toDoubleOrNull() ?: 0.0) <= 0) {
            logger.warn { "late_close: position $positionId no longer open on exchange (likely closed by TP/SL)" }
            return ExecutionResult(status = ExecutionStatus.REJECTED, message = "late_close: position no longer open")
        }

        val positionSize = position.size

        val linkId = OrderLinkIdFactory.generate(symbol, "close")

        val body = buildJsonObject {
            put("category", "linear")
            put("symbol", symbol)
            put("side", closeSide)
            put("orderType", "Market")
            put("qty", positionSize)
            put("reduceOnly", true)
            put("orderLinkId", linkId)
        }.toString()

        return try {
            val result = restClient.createOrder(body)
            logger.info { "Close order: ${result.orderId} ($linkId) for $symbol" }
            ExecutionResult(status = ExecutionStatus.ACCEPTED, orderId = result.orderId, message = linkId)
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            logger.error(e) { "Failed to close position $positionId" }
            ExecutionResult(status = ExecutionStatus.FAILED, message = e.message)
        }
    }
}
