package com.marketdump.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class MakerEntryPolicyTest {

    private val tick = BigDecimal("0.5")

    @Test
    fun `LONG quotes join the bid without crossing and never exceed the signal`() {
        // bid below signal → join the bid (floored).
        assertEquals(0, BigDecimal("99.5").compareTo(MakerEntryPolicy.quote(SignalDirection.LONG, 100.0, 99.7, 100.3, tick)))
        // bid ABOVE signal → capped at the signal (never worse than signal).
        assertEquals(0, BigDecimal("100.0").compareTo(MakerEntryPolicy.quote(SignalDirection.LONG, 100.0, 100.9, 101.2, tick)))
    }

    @Test
    fun `SHORT quotes join the ask rounded UP and never fall below the signal`() {
        assertEquals(0, BigDecimal("100.5").compareTo(MakerEntryPolicy.quote(SignalDirection.SHORT, 100.0, 99.8, 100.2, tick)))
        assertEquals(0, BigDecimal("100.0").compareTo(MakerEntryPolicy.quote(SignalDirection.SHORT, 100.0, 98.9, 99.2, tick)))
    }

    @Test
    fun `tick rounding is exact BigDecimal arithmetic, no float drift`() {
        val fineTick = BigDecimal("0.1")
        // 64137.3 / 0.1 is not exactly representable in doubles; BigDecimal must land on the grid.
        assertEquals(0, BigDecimal("64137.3").compareTo(MakerEntryPolicy.tickFloor(64137.3, fineTick)))
        assertEquals(0, BigDecimal("64137.3").compareTo(MakerEntryPolicy.tickCeil(64137.3, fineTick)))
        assertEquals(0, BigDecimal("64137.2").compareTo(MakerEntryPolicy.tickFloor(64137.26, fineTick)))
        assertEquals(0, BigDecimal("64137.3").compareTo(MakerEntryPolicy.tickCeil(64137.26, fineTick)))
    }

    @Test
    fun `chase is measured FROM THE SIGNAL and only in the adverse direction`() {
        // LONG: adverse = up. +30bps from signal 100 → 100.30.
        assertTrue(MakerEntryPolicy.chaseExceeded(SignalDirection.LONG, 100.0, 100.31, maxChaseBps = 25.0))
        assertFalse(MakerEntryPolicy.chaseExceeded(SignalDirection.LONG, 100.0, 100.20, maxChaseBps = 25.0))
        // Favorable movement (down for LONG) never triggers the chase guard.
        assertFalse(MakerEntryPolicy.chaseExceeded(SignalDirection.LONG, 100.0, 98.0, maxChaseBps = 25.0))
        // SHORT mirrors: adverse = down.
        assertTrue(MakerEntryPolicy.chaseExceeded(SignalDirection.SHORT, 100.0, 99.69, maxChaseBps = 25.0))
        assertFalse(MakerEntryPolicy.chaseExceeded(SignalDirection.SHORT, 100.0, 100.4, maxChaseBps = 25.0))
    }

    @Test
    fun `signal age guard`() {
        assertFalse(MakerEntryPolicy.signalAgeExceeded(nowMs = 900_000, signalTimeMs = 0, maxSignalAgeSeconds = 900))
        assertTrue(MakerEntryPolicy.signalAgeExceeded(nowMs = 900_001, signalTimeMs = 0, maxSignalAgeSeconds = 900))
    }

    @Test
    fun `NEUTRAL direction is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            MakerEntryPolicy.quote(SignalDirection.NEUTRAL, 100.0, 99.0, 101.0, tick)
        }
    }
}
