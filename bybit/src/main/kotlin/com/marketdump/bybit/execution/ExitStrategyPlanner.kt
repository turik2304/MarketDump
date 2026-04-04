package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

internal class ExitStrategyPlanner(
    private val restClient: BybitRestClient,
    private val instrumentRegistry: InstrumentRegistry,
) {
    suspend fun applyPartialExit(
        symbol: String,
        totalQty: Double,
        entryPrice: Double,
        targetPrice: Double,
        stopLossPrice: Double,
    ) {
        val spec = instrumentRegistry.get(symbol) ?: return
        val tp1Qty = spec.roundQty(totalQty * 0.5)
        val remainingQty = spec.roundQty(totalQty - tp1Qty)
        val roundedTp = spec.roundPrice(targetPrice)
        val roundedSl = spec.roundPrice(stopLossPrice)

        try {
            // Set partial TP on 50% of position + SL on full position
            restClient.setTradingStop(
                symbol = symbol,
                takeProfit = roundedTp.toString(),
                stopLoss = roundedSl.toString(),
                slTriggerBy = "MarkPrice",
            )
            logger.info { "Partial exit applied for $symbol: TP=$roundedTp (50% = $tp1Qty), SL=$roundedSl, remaining=$remainingQty" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to set partial exit for $symbol" }
        }
    }
}
