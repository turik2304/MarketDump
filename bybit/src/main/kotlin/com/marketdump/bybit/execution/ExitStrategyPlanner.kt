package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

internal class ExitStrategyPlanner(
    private val restClient: BybitRestClient,
    private val instrumentRegistry: InstrumentRegistry,
) {
    suspend fun applyExitStrategy(
        symbol: String,
        entryPrice: Double,
        targetPrice: Double,
        stopLossPrice: Double,
    ) {
        val spec = instrumentRegistry.get(symbol) ?: return

        val tp1Price = spec.roundPrice(targetPrice)
        val slPrice = spec.roundPrice(stopLossPrice)

        try {
            restClient.setTradingStop(
                symbol = symbol,
                takeProfit = tp1Price.toString(),
                stopLoss = slPrice.toString(),
                slTriggerBy = "MarkPrice",
            )
            logger.info { "Exit strategy applied for $symbol: TP=$tp1Price, SL=$slPrice" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to set exit strategy for $symbol" }
        }
    }
}
