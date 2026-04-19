package com.marketdump.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WorkerHeartbeatRegistryTest {

    private class FakeClock(var now: Instant = Instant.parse("2026-04-19T00:00:00Z")) {
        fun advance(amount: kotlin.time.Duration) { now += amount }
    }

    @Test
    fun `unknown worker is stale`() {
        val reg = WorkerHeartbeatRegistry()
        assertTrue(reg.isStale("ghost", 5.minutes))
    }

    @Test
    fun `recordAttempt marks worker not stale within threshold`() {
        val clock = FakeClock()
        val reg = WorkerHeartbeatRegistry(now = { clock.now })
        reg.recordAttempt("analysis-cycle")
        clock.advance(30.seconds)
        assertFalse(reg.isStale("analysis-cycle", 5.minutes))
    }

    @Test
    fun `worker becomes stale past threshold`() {
        val clock = FakeClock()
        val reg = WorkerHeartbeatRegistry(now = { clock.now })
        reg.recordAttempt("analysis-cycle")
        clock.advance(6.minutes)
        assertTrue(reg.isStale("analysis-cycle", 5.minutes))
    }

    @Test
    fun `recordSuccess preserves lastAttemptAt`() {
        val clock = FakeClock()
        val reg = WorkerHeartbeatRegistry(now = { clock.now })
        reg.recordAttempt("w")
        val attemptAt = clock.now
        clock.advance(2.seconds)
        reg.recordSuccess("w")
        val r = reg.snapshot()["w"]!!
        assertEquals(attemptAt, r.lastAttemptAt)
        assertEquals(clock.now, r.lastSuccessAt)
        assertNull(r.lastFailureAt)
        assertNull(r.lastFailure)
    }

    @Test
    fun `recordFailure captures message and timestamp`() {
        val clock = FakeClock()
        val reg = WorkerHeartbeatRegistry(now = { clock.now })
        reg.recordAttempt("w")
        clock.advance(1.seconds)
        reg.recordFailure("w", IllegalStateException("boom"))
        val r = reg.snapshot()["w"]!!
        assertNotNull(r.lastFailureAt)
        assertEquals("boom", r.lastFailure)
        assertEquals(clock.now, r.lastFailureAt)
    }

    @Test
    fun `success after failure does not clear last failure`() {
        val clock = FakeClock()
        val reg = WorkerHeartbeatRegistry(now = { clock.now })
        reg.recordAttempt("w")
        reg.recordFailure("w", RuntimeException("prev"))
        clock.advance(10.seconds)
        reg.recordAttempt("w")
        reg.recordSuccess("w")
        val r = reg.snapshot()["w"]!!
        assertNotNull(r.lastSuccessAt)
        // Prior failure is retained for audit — last success is independent.
        assertEquals("prev", r.lastFailure)
    }

    @Test
    fun `snapshot is an immutable copy`() {
        val reg = WorkerHeartbeatRegistry()
        reg.recordAttempt("a")
        val snap = reg.snapshot()
        reg.recordAttempt("b")
        // Original snapshot shouldn't change.
        assertEquals(1, snap.size)
        assertTrue(snap.containsKey("a"))
    }
}
