package com.marketdump.app.logging

import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalUuidApi::class)
class RecentEventRingBufferTest {

    private fun event(eventType: String = "TEST") = TelemetryEvent(
        id = Uuid.random().toString(),
        timestamp = Clock.System.now(),
        severity = Severity.WARN,
        eventType = eventType,
        module = "test",
        loggerName = "test-logger",
        workerName = null,
        cycleId = null,
        decisionId = null,
        symbol = null,
        provider = null,
        modelId = null,
        message = "msg",
    )

    @Test
    fun `snapshot returns events in insertion order`() {
        val buf = RecentEventRingBuffer(capacity = 5)
        repeat(3) { i -> buf.push(event("E$i")) }
        val snap = buf.snapshot()
        assertEquals(listOf("E0", "E1", "E2"), snap.map { it.eventType })
    }

    @Test
    fun `push past capacity evicts oldest`() {
        val buf = RecentEventRingBuffer(capacity = 3)
        repeat(5) { i -> buf.push(event("E$i")) }
        val snap = buf.snapshot()
        assertEquals(3, snap.size)
        assertEquals(listOf("E2", "E3", "E4"), snap.map { it.eventType })
    }

    @Test
    fun `concurrent push is safe`() {
        val capacity = 50
        val buf = RecentEventRingBuffer(capacity = capacity)
        val threadCount = 16
        val perThread = 200
        val pool = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val pushed = AtomicInteger(0)
        try {
            repeat(threadCount) {
                pool.submit {
                    start.await()
                    repeat(perThread) {
                        buf.push(event("E${pushed.incrementAndGet()}"))
                    }
                    done.countDown()
                }
            }
            start.countDown()
            done.await()
        } finally {
            pool.shutdownNow()
        }
        // No corruption: snapshot is exactly capacity, all entries are valid events.
        val snap = buf.snapshot()
        assertEquals(capacity, snap.size)
        assertEquals(capacity, snap.distinctBy { it.id }.size)
    }
}
