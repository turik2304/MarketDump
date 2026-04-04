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
        val roundedTp = spec.roundPrice(targetPrice)
        val roundedSl = spec.roundPrice(stopLossPrice)

        try {
            // Set partial TP on 50% of position via tpslMode=Partial
            restClient.setTradingStop(
                symbol = symbol,
                takeProfit = roundedTp.toString(),
                stopLoss = roundedSl.toString(),
                tpslMode = "Partial",
                tpSize = tp1Qty.toString(),
                slTriggerBy = "MarkPrice",
            )
            logger.info { "Partial exit applied for $symbol: TP=$roundedTp (qty=$tp1Qty of $totalQty), SL=$roundedSl" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to set partial exit for $symbol, falling back to full TP/SL" }
            try {
                restClient.setTradingStop(
                    symbol = symbol,
                    takeProfit = roundedTp.toString(),
                    stopLoss = roundedSl.toString(),
                    slTriggerBy = "MarkPrice",
                )
            } catch (fallbackErr: Exception) {
                logger.error(fallbackErr) { "Full TP/SL fallback also failed for $symbol" }
            }
        }
    }
}
