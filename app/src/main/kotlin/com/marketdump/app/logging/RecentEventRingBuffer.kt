package com.marketdump.app.logging

import com.marketdump.core.model.telemetry.TelemetryEvent
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded in-memory ring buffer of recent telemetry events (Phase 3c-telemetry §3c.4b).
 *
 * `HealthHttpServer` reads from this buffer to populate `/status.recentTelemetryEvents`
 * so the health path never queries the database. Mirrors the cached `RuntimeSnapshot`
 * pattern from Phase 3b-ops — health surfaces must not block on DB I/O exactly when
 * an oncall needs visibility most.
 *
 * Restart loses the buffer; the durable record lives in `telemetry_events`.
 */
class RecentEventRingBuffer(private val capacity: Int = 50) {

    private val deque = ArrayDeque<TelemetryEvent>(capacity)
    private val lock = ReentrantLock()

    fun push(event: TelemetryEvent): Unit = lock.withLock {
        if (deque.size >= capacity) {
            deque.removeFirst()
        }
        deque.addLast(event)
    }

    fun snapshot(): List<TelemetryEvent> = lock.withLock { deque.toList() }

    fun size(): Int = lock.withLock { deque.size }
}
