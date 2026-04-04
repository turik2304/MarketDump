package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.math.abs

private val logger = KotlinLogging.logger {}
private const val TP1_FRACTION = 0.5
private const val TRAILING_STOP_ATR_MULTIPLIER = 1.5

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
        val tp1Qty = spec.roundQty(totalQty * TP1_FRACTION)
        val roundedTp = spec.roundPrice(targetPrice)
        val roundedSl = spec.roundPrice(stopLossPrice)
        val trailDistance = spec.roundPrice(abs(entryPrice - stopLossPrice) * TRAILING_STOP_ATR_MULTIPLIER)

        try {
            restClient.setTradingStop(
                symbol = symbol,
                takeProfit = roundedTp.toString(),
                stopLoss = roundedSl.toString(),
                tpslMode = "Partial",
                tpSize = tp1Qty.toString(),
                trailingStop = if (trailDistance > 0) trailDistance.toString() else null,
                slTriggerBy = "MarkPrice",
            )
            logger.info { "Partial exit applied for $symbol: TP=$roundedTp (qty=$tp1Qty), SL=$roundedSl, trail=$trailDistance" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to set partial exit for $symbol — position has SL from order only" }
        }
    }
}
