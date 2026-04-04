package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitInstrumentInfo
import com.marketdump.bybit.client.BybitRestClient
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Trading pair specification from Bybit's instruments-info endpoint.
 *
 * Used to validate and round order quantities/prices before submission.
 * Guards against divide-by-zero: returns input unchanged if step/tick is zero.
 */
internal data class InstrumentSpec(
    val symbol: String,
    val baseCoin: String,
    val quoteCoin: String,
    val minOrderQty: Double,
    val maxOrderQty: Double,
    val qtyStep: Double,
    val tickSize: Double,
    val minLeverage: Double,
    val maxLeverage: Double,
) {
    fun roundQty(qty: Double): Double {
        if (qtyStep <= 0.0) return qty
        return (qty / qtyStep).toLong() * qtyStep
    }

    fun roundPrice(price: Double): Double {
        if (tickSize <= 0.0) return price
        return (price / tickSize).toLong() * tickSize
    }

    fun validateOrder(qty: Double, price: Double? = null): List<String> {
        val errors = mutableListOf<String>()
        if (qty < minOrderQty) errors += "qty $qty < min $minOrderQty"
        if (qty > maxOrderQty) errors += "qty $qty > max $maxOrderQty"
        if (price != null && tickSize > 0.0) {
            val rounded = roundPrice(price)
            if (kotlin.math.abs(price - rounded) > tickSize * 0.01) {
                errors += "price $price not aligned to tickSize $tickSize"
            }
        }
        return errors
    }
}

/**
 * Cache of trading pair specifications loaded from Bybit on startup.
 *
 * Must call [load] before use. Provides [InstrumentSpec] for order validation and rounding.
 * Filters to "Trading" status instruments only. Refresh daily for production use.
 */
internal class InstrumentRegistry(private val restClient: BybitRestClient) {

    private val specs = mutableMapOf<String, InstrumentSpec>()

    suspend fun load() {
        try {
            val result = restClient.getInstrumentsInfo()
            for (info in result.list) {
                if (info.status != "Trading") continue
                specs[info.symbol] = info.toSpec()
            }
            logger.info { "Loaded ${specs.size} instrument specs" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to load instrument specs" }
        }
    }

    fun get(symbol: String): InstrumentSpec? = specs[symbol]

    fun getOrThrow(symbol: String): InstrumentSpec =
        specs[symbol] ?: throw IllegalStateException("No instrument spec for $symbol")

    private fun BybitInstrumentInfo.toSpec() = InstrumentSpec(
        symbol = symbol,
        baseCoin = baseCoin,
        quoteCoin = quoteCoin,
        minOrderQty = lotSizeFilter.minOrderQty.toDoubleOrDefault(0.0),
        maxOrderQty = lotSizeFilter.maxOrderQty.toDoubleOrDefault(0.0),
        qtyStep = lotSizeFilter.qtyStep.toDoubleOrDefault(0.001),
        tickSize = priceFilter.tickSize.toDoubleOrDefault(0.01),
        minLeverage = leverageFilter.minLeverage.toDoubleOrDefault(1.0),
        maxLeverage = leverageFilter.maxLeverage.toDoubleOrDefault(100.0),
    )

    private fun String.toDoubleOrDefault(default: Double): Double {
        val parsed = toDoubleOrNull() ?: return default
        return if (parsed == 0.0 && default != 0.0) default else parsed
    }
}
