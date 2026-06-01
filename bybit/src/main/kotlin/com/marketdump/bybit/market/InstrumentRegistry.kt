package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitInstrumentInfo
import com.marketdump.bybit.client.BybitRestClient
import io.github.oshai.kotlinlogging.KotlinLogging
import java.math.BigDecimal
import java.math.RoundingMode

private val logger = KotlinLogging.logger {}

/**
 * Round [value] to a multiple of [step] using BigDecimal — the String constructor avoids the
 * binary-float error that made naive `(value / step).toLong() * step` mis-round (e.g. 72691.7/0.1
 * truncating to 72691.6) and emit artifact decimals via `Double.toString()` (e.g. 0.07000000000000001
 * → Bybit "Qty invalid"). Result is formatted at the step's decimal scale. [RoundingMode.DOWN] floors
 * (qty — never exceed intended size); [RoundingMode.HALF_UP] rounds to nearest (price). Returns [value]
 * unchanged when [step] <= 0.
 */
private fun roundToStep(value: Double, step: Double, mode: RoundingMode): BigDecimal {
    val valueBd = BigDecimal(value.toString())
    if (step <= 0.0) return valueBd
    val stepBd = BigDecimal(step.toString())
    val scale = stepBd.stripTrailingZeros().scale().coerceAtLeast(0)
    return valueBd.divide(stepBd, 0, mode).multiply(stepBd).setScale(scale, RoundingMode.HALF_UP)
}

/** True when [value] is an exact integer multiple of [step] (BigDecimal-exact, no float error). */
private fun isAligned(value: Double, step: Double): Boolean =
    BigDecimal(value.toString()).remainder(BigDecimal(step.toString())).compareTo(BigDecimal.ZERO) == 0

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
    /** Floor qty to [qtyStep] (never round up beyond the intended size). */
    fun roundQty(qty: Double): Double = roundToStep(qty, qtyStep, RoundingMode.DOWN).toDouble()

    /** Round price to the nearest [tickSize]. */
    fun roundPrice(price: Double): Double = roundToStep(price, tickSize, RoundingMode.HALF_UP).toDouble()

    /** Exchange-ready qty string — floored to [qtyStep], at the step's scale, no float artifacts. */
    fun formatQty(qty: Double): String = roundToStep(qty, qtyStep, RoundingMode.DOWN).toPlainString()

    /**
     * Exchange-ready price string — rounded to [tickSize] at the tick's scale, no float artifacts.
     * [mode] lets callers preserve a directional trigger's side: round a take-profit/stop AWAY from
     * entry (CEILING when it must stay above, FLOOR when it must stay below) so nearest-rounding can't
     * flip it onto the wrong side of the market for coarse-tick instruments.
     */
    fun formatPrice(price: Double, mode: RoundingMode = RoundingMode.HALF_UP): String =
        roundToStep(price, tickSize, mode).toPlainString()

    fun validateOrder(qty: Double, price: Double? = null): List<String> {
        val errors = mutableListOf<String>()
        if (qty < minOrderQty) errors += "qty $qty < min $minOrderQty"
        if (maxOrderQty > 0.0 && qty > maxOrderQty) errors += "qty $qty > max $maxOrderQty"
        if (qtyStep > 0.0 && !isAligned(qty, qtyStep)) errors += "qty $qty not aligned to qtyStep $qtyStep"
        if (price != null && tickSize > 0.0 && !isAligned(price, tickSize)) {
            errors += "price $price not aligned to tickSize $tickSize"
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
