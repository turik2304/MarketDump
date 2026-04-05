package com.marketdump.strategy

import com.marketdump.core.config.AppConfig
import kotlin.math.abs
import kotlin.math.min

/**
 * Conservative Kelly position sizing (ADR-001 §9.2).
 *
 * Formula: positionSize = (portfolio * maxRiskPerTrade) / |entry - stopLoss|
 * Capped by: min(calculated, portfolio * maxPositionSize)
 */
internal class PositionSizer(private val config: AppConfig) {

    fun calculate(
        portfolioUsd: Double,
        entryPrice: Double,
        stopLossPrice: Double,
    ): Double {
        val slDistance = abs(entryPrice - stopLossPrice)
        if (slDistance <= 0 || entryPrice <= 0 || portfolioUsd <= 0) return 0.0

        val maxRiskUsd = portfolioUsd * (config.maxRiskPerTradePercent / 100.0)
        val positionQty = maxRiskUsd / slDistance
        val positionValueUsd = positionQty * entryPrice

        val maxPositionValueUsd = portfolioUsd * (config.maxPositionSizePercent / 100.0)
        val cappedValueUsd = min(positionValueUsd, maxPositionValueUsd)

        return (cappedValueUsd / portfolioUsd) * 100.0
    }
}
