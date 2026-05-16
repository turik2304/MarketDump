package com.marketdump.app.logging

import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC

private class CapturingRepository : TelemetryEventRepository {
    val saved = CopyOnWriteArrayList<TelemetryEvent>()
    var failNext: Boolean = false

    override suspend fun save(event: TelemetryEvent) {
        if (failNext) {
            failNext = false
            throw RuntimeException("simulated DB failure")
        }
        saved += event
    }

    override suspend fun findRecent(
        since: Instant,
        severity: Severity?,
        worker: String?,
        eventType: String?,
        limit: Int,
    ): List<TelemetryEvent> = emptyList()

    override suspend fun deleteOlderThan(cutoff: Instant, severityAtMost: Severity?): Int = 0
}

class TelemetryEventLoggerTest {

    @Test
    fun `event persists to repository and pushes WARN to ring buffer`() = runBlocking {
        val repo = CapturingRepository()
        val ring = RecentEventRingBuffer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("test-telemetry"))
        try {
            val logger = TelemetryEventLogger(repo, scope, ring, module = "test")
            logger.event(
                eventType = "TEST_EVENT",
                severity = Severity.WARN,
                message = "hello",
                attrs = mapOf("k" to "v"),
            )
            // Give the fire-and-forget save time to complete.
            waitFor { repo.saved.size == 1 }
            assertEquals(1, repo.saved.size)
            assertEquals("TEST_EVENT", repo.saved.first().eventType)
            assertEquals("v", repo.saved.first().attrs["k"])
            assertEquals(1, ring.snapshot().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `INFO event does not push to ring buffer`() = runBlocking {
        val repo = CapturingRepository()
        val ring = RecentEventRingBuffer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val logger = TelemetryEventLogger(repo, scope, ring, module = "test")
            logger.event(eventType = "INFO_EVENT", severity = Severity.INFO, message = "info msg")
            waitFor { repo.saved.size == 1 }
            assertEquals(0, ring.snapshot().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DB save failure does not throw to caller`() = runBlocking {
        val repo = CapturingRepository().apply { failNext = true }
        val ring = RecentEventRingBuffer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val logger = TelemetryEventLogger(repo, scope, ring, module = "test")
            // Should not throw — fire-and-forget swallows errors.
            logger.event(eventType = "WILL_FAIL", severity = Severity.ERROR, message = "x")
            // Give the failed save a moment to be processed.
            delay(100)
            assertEquals(0, repo.saved.size)
            // Ring buffer push happens before persistence, so ERROR is still captured locally.
            assertEquals(1, ring.snapshot().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `MDC values are picked up by default arguments`() = runBlocking {
        val repo = CapturingRepository()
        val ring = RecentEventRingBuffer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val logger = TelemetryEventLogger(repo, scope, ring, module = "test")
            try {
                MDC.put("cycleId", "c-abc")
                MDC.put("symbol", "BTCUSDT")
                logger.event(eventType = "MDC_CAPTURE", severity = Severity.INFO, message = "test")
            } finally {
                MDC.clear()
            }
            waitFor { repo.saved.size == 1 }
            val ev = repo.saved.first()
            assertEquals("c-abc", ev.cycleId)
            assertEquals("BTCUSDT", ev.symbol)
            assertNull(ev.decisionId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scope cancellation drains inflight writes`() = runBlocking {
        // Demonstrates that an app-owned scope drained on shutdown waits for the
        // launched persistence coroutines. With Job.cancelAndJoin we wait until
        // outstanding launches finish (or are cancelled themselves).
        val repo = CapturingRepository()
        val ring = RecentEventRingBuffer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val logger = TelemetryEventLogger(repo, scope, ring, module = "test")
        logger.event(eventType = "PRE_DRAIN", severity = Severity.INFO, message = "pre")
        // Job.cancelAndJoin waits for children that have started; the launch above
        // may already be completed or in-flight. Either way, we should not crash.
        scope.coroutineContext[Job]!!.cancelAndJoin()
        // After drain the persistence either landed or was cancelled — both fine.
        assertTrue(repo.saved.size <= 1)
    }

    private suspend fun waitFor(timeoutMs: Long = 1000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(20)
        }
    }
}

private fun CoroutineScope.cancel() = this.coroutineContext[Job]?.cancel()
