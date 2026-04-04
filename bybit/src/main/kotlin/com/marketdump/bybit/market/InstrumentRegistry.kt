package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitInstrumentInfo
import com.marketdump.bybit.client.BybitRestClient
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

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
    fun roundQty(qty: Double): Double =
        (qty / qtyStep).toLong() * qtyStep

    fun roundPrice(price: Double): Double =
        (price / tickSize).toLong() * tickSize

    fun validateOrder(qty: Double, price: Double?): List<String> {
        val errors = mutableListOf<String>()
        if (qty < minOrderQty) errors += "qty $qty < min $minOrderQty"
        if (qty > maxOrderQty) errors += "qty $qty > max $maxOrderQty"
        return errors
    }
}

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

    private fun String.toDoubleOrDefault(default: Double): Double =
        toDoubleOrNull() ?: default
}
