package com.marketdump.bybit.market

import java.math.RoundingMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regression tests for the order-precision bug that surfaced once the AI started producing
 * tradable decisions: naive `Double` rounding `(x / step).toLong() * step` mis-rounded prices
 * (72691.7 → 72691.6, false-rejected as "not aligned to tickSize") and emitted artifact decimals
 * via `Double.toString()` (e.g. 0.07000000000000001 → Bybit 10001 "Qty invalid").
 */
class InstrumentSpecTest {

    private fun spec(
        qtyStep: Double = 0.001,
        tickSize: Double = 0.1,
        minOrderQty: Double = 0.001,
        maxOrderQty: Double = 1_000_000.0,
    ) = InstrumentSpec(
        symbol = "BTCUSDT",
        baseCoin = "BTC",
        quoteCoin = "USDT",
        minOrderQty = minOrderQty,
        maxOrderQty = maxOrderQty,
        qtyStep = qtyStep,
        tickSize = tickSize,
        minLeverage = 1.0,
        maxLeverage = 100.0,
    )

    @Test
    fun `tick-aligned price is preserved exactly (the 72691_7 float trap)`() {
        val s = spec(tickSize = 0.1)
        assertEquals("72691.7", s.formatPrice(72691.7))
        assertEquals(72691.7, s.roundPrice(72691.7))
        // The old code false-rejected this aligned price; it must now pass validation.
        assertTrue(s.validateOrder(qty = 0.01, price = 72691.7).none { "tickSize" in it })
    }

    @Test
    fun `price rounds to the nearest tick`() {
        val s = spec(tickSize = 0.1)
        assertEquals("70511.1", s.formatPrice(70511.149))
    }

    @Test
    fun `qty formats cleanly with no binary-float artifacts (the 0_07 trap)`() {
        val s = spec(qtyStep = 0.01)
        val q = s.formatQty(0.07)
        assertEquals("0.07", q)
        assertTrue(!q.contains("000000") && !q.contains("E"), "qty must not carry float artifacts: $q")
    }

    @Test
    fun `qty floors down to step (never rounds up beyond intended size)`() {
        val s = spec(qtyStep = 0.01)
        assertEquals("0.05", s.formatQty(0.0599))
        assertEquals(0.05, s.roundQty(0.0599))
    }

    @Test
    fun `qty below minOrderQty is rejected`() {
        val s = spec(qtyStep = 0.001, minOrderQty = 0.001)
        val errors = s.validateOrder(qty = 0.0)
        assertTrue(errors.any { "min" in it }, "expected a min-qty error, got $errors")
    }

    @Test
    fun `aligned qty and price pass validation`() {
        val s = spec(qtyStep = 0.01, tickSize = 0.1, minOrderQty = 0.01)
        assertTrue(s.validateOrder(qty = 0.05, price = 72691.7).isEmpty())
    }

    @Test
    fun `half-unit tick scale rounds correctly (tick 0_5)`() {
        val s = spec(tickSize = 0.5)
        assertEquals("100.5", s.formatPrice(100.3))
    }

    @Test
    fun `fine tick scale keeps the step's decimals (tick 0_001)`() {
        val s = spec(tickSize = 0.001)
        assertEquals("3000.123", s.formatPrice(3000.1234))
    }

    @Test
    fun `directional rounding keeps a trigger on the correct side of entry`() {
        val s = spec(tickSize = 0.0001)
        // SHORT take-profit must stay BELOW entry → FLOOR (nearest would round 0.00097 up to 0.0010).
        assertEquals("0.0009", s.formatPrice(0.00097, RoundingMode.FLOOR))
        // SHORT stop-loss must stay ABOVE entry → CEILING.
        assertEquals("0.0011", s.formatPrice(0.00103, RoundingMode.CEILING))
        // The hazard the directional mode avoids: nearest rounding flips 0.00097 up.
        assertEquals("0.0010", s.formatPrice(0.00097))
    }
}
