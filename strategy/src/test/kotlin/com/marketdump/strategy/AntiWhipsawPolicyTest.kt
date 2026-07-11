package com.marketdump.strategy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Pins the PURE policy's semantics — including the two DIFFERENT boundary rules the live restraint
 * uses (per-symbol inclusive, breaker exclusive) and the earlier-cluster-restoration scan the
 * restraint's own characterization suite exercises through the full class.
 */
class AntiWhipsawPolicyTest {

    private fun t(h: Int): Instant = Instant.fromEpochMilliseconds(h * 3_600_000L)

    private val lookback = 8.hours   // e.g. 4 cycles × 2h
    private val cooldown = 4.hours   // e.g. 2 cycles × 2h

    @Test
    fun `per-symbol cooldown boundary is INCLUSIVE (closedAt + cooldown == now still blocks)`() {
        assertTrue(AntiWhipsawPolicy.symbolStillCooling(t(0), now = t(4), cooldown = cooldown))
        assertFalse(AntiWhipsawPolicy.symbolStillCooling(t(0), now = t(4) + 1.hours, cooldown = cooldown))
    }

    @Test
    fun `breaker still-cooling boundary is EXCLUSIVE (closedAt + cooldown == now does NOT qualify)`() {
        val stops = listOf(t(0), t(1), t(2)) // 3 stops inside any 8h window
        // now exactly at t(2)+cooldown: candidate t(2) fails the strict > check; earlier ones too.
        assertNull(AntiWhipsawPolicy.activeClusterTail(stops, now = t(6), lookback = lookback, cooldown = cooldown, stopCountThreshold = 3))
        // one ms earlier: still cooling.
        assertEquals(
            t(2),
            AntiWhipsawPolicy.activeClusterTail(
                stops,
                now = Instant.fromEpochMilliseconds(t(6).toEpochMilliseconds() - 1),
                lookback = lookback,
                cooldown = cooldown,
                stopCountThreshold = 3,
            ),
        )
    }

    @Test
    fun `cluster window is inclusive of both bounds`() {
        val stops = listOf(t(0), t(8), t(4))
        // Window ending at t(8) with 8h lookback spans [t(0), t(8)] inclusive → all 3 count.
        assertEquals(3, AntiWhipsawPolicy.clusterCountEndingAt(stops, tail = t(8), lookback = lookback))
        // Window ending at t(4): [t(-4), t(4)] → t(8) is out.
        assertEquals(2, AntiWhipsawPolicy.clusterCountEndingAt(stops, tail = t(4), lookback = lookback))
    }

    @Test
    fun `an earlier still-cooling cluster is restored when a later ISOLATED stop cannot anchor one`() {
        // Cluster at t(0),t(1),t(2); later isolated stop at t(11) whose lookback window holds only itself.
        // Use a LONG cooldown (12h) so the earlier cluster is still cooling at now=t(12).
        val longCooldown = 12.hours
        val stops = listOf(t(0), t(1), t(2), t(11))
        val tail = AntiWhipsawPolicy.activeClusterTail(
            stops,
            now = t(12),
            lookback = 2.hours, // t(11)'s window [t(9),t(11)] holds only itself
            cooldown = longCooldown,
            stopCountThreshold = 3,
        )
        // t(11) fails the threshold; the scan must fall back to t(2) (cluster of 3 within [t(0),t(2)]).
        assertEquals(t(2), tail)
    }

    @Test
    fun `input order does not matter`() {
        val shuffled = listOf(t(2), t(0), t(1))
        assertEquals(
            t(2),
            AntiWhipsawPolicy.activeClusterTail(shuffled, now = t(3), lookback = lookback, cooldown = cooldown, stopCountThreshold = 3),
        )
    }
}
