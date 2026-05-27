package com.marketdump.santiment.client

import com.marketdump.core.config.AppConfig
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.ktor.http.Headers
import io.ktor.http.headersOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class InMemorySantimentQuotaStateTest {

    private val config = AppConfig.DEFAULT.copy(
        santimentSoftDegradeEnabled = true,
        santimentMonthlyQuotaLimit = 80_000,
        santimentSoftDegradeThreshold = 70_000,
        santimentQuotaPressureThreshold = 10_000,
    )

    private fun fixedInstant(iso: String): Instant = Instant.parse(iso)

    private class CapturingEmitter : TelemetryEmitter {
        val events: MutableList<Pair<String, Map<String, String>>> = mutableListOf()
        override fun event(
            eventType: String,
            severity: Severity,
            message: String,
            attrs: Map<String, String>,
            throwable: Throwable?,
            sampleRate: Int,
        ) {
            events += eventType to attrs
        }
    }

    private fun quotaHeaders(month: Int? = null, hour: Int? = null, minute: Int? = null): Headers =
        headersOf(
            *listOfNotNull(
                month?.let { "x-ratelimit-remaining-month" to listOf(it.toString()) },
                hour?.let { "x-ratelimit-remaining-hour" to listOf(it.toString()) },
                minute?.let { "x-ratelimit-remaining-minute" to listOf(it.toString()) },
            ).toTypedArray()
        )

    @Test
    fun `missing headers leave snapshot fields null without throwing`() {
        val state = InMemorySantimentQuotaState(config)
        state.update(headersOf(), fixedInstant("2026-05-27T00:00:00Z"))
        val snapshot = state.snapshot()
        assertNull(snapshot.remainingMonth)
        assertNull(snapshot.remainingHour)
        assertFalse(snapshot.softDegradeActive)
        assertNotNull(snapshot.updatedAt)
    }

    @Test
    fun `crossing soft-degrade threshold latches degrade and emits ACTIVATED once`() {
        val state = InMemorySantimentQuotaState(config)
        val emitter = CapturingEmitter()
        val now = fixedInstant("2026-05-27T00:00:00Z")

        // 10000 remaining = 70000 used = threshold reached
        state.update(quotaHeaders(month = 10_000), now, emitter)
        assertTrue(state.snapshot().softDegradeActive)
        assertEquals(1, emitter.events.count { it.first == EventType.SANTIMENT_SOFT_DEGRADE_ACTIVATED })

        // Another response below threshold within the same month — no duplicate ACTIVATED
        state.update(quotaHeaders(month = 5_000), now + 1.hours, emitter)
        assertEquals(1, emitter.events.count { it.first == EventType.SANTIMENT_SOFT_DEGRADE_ACTIVATED })
        assertTrue(state.snapshot().softDegradeActive)

        // Even if remaining bounces back UP within the month, latch holds
        state.update(quotaHeaders(month = 20_000), now + 2.hours, emitter)
        assertTrue(state.snapshot().softDegradeActive, "Soft-degrade must stay latched within the UTC month")
    }

    @Test
    fun `pressure event fires once per hour even on repeated low-remaining responses`() {
        val state = InMemorySantimentQuotaState(config)
        val emitter = CapturingEmitter()
        val t0 = fixedInstant("2026-05-27T00:00:00Z")

        // Below pressure threshold (10K) but above soft-degrade trigger (which fires at >=70K used = <=10K remaining)
        state.update(quotaHeaders(month = 5_000), t0, emitter)
        state.update(quotaHeaders(month = 4_000), t0 + 30.minutes, emitter)
        assertEquals(1, emitter.events.count { it.first == EventType.SANTIMENT_QUOTA_PRESSURE })

        // After dedup window
        state.update(quotaHeaders(month = 3_000), t0 + 61.minutes, emitter)
        assertEquals(2, emitter.events.count { it.first == EventType.SANTIMENT_QUOTA_PRESSURE })
    }

    @Test
    fun `UTC month rollover deactivates soft-degrade`() {
        val state = InMemorySantimentQuotaState(config)
        val emitter = CapturingEmitter()
        val mayLatch = fixedInstant("2026-05-15T00:00:00Z")
        state.update(quotaHeaders(month = 9_000), mayLatch, emitter)
        assertTrue(state.snapshot().softDegradeActive)

        // Same month — still latched
        state.update(quotaHeaders(month = 50_000), mayLatch + 5.days, emitter)
        assertTrue(state.snapshot().softDegradeActive)

        // Next month, fresh quota — DEACTIVATED + ACTIVATED counts reset
        val juneFresh = fixedInstant("2026-06-01T00:01:00Z")
        state.update(quotaHeaders(month = 80_000), juneFresh, emitter)
        assertFalse(state.snapshot().softDegradeActive, "Latch must reset on UTC month rollover")
        assertEquals(1, emitter.events.count { it.first == EventType.SANTIMENT_SOFT_DEGRADE_DEACTIVATED })
    }

    @Test
    fun `429 emits SANTIMENT_QUOTA_EXHAUSTED with retry hint`() {
        val state = InMemorySantimentQuotaState(config)
        val emitter = CapturingEmitter()
        val headers = headersOf(
            "x-ratelimit-remaining-month" to listOf("0"),
            "retry-after" to listOf("120"),
        )
        state.update(headers, fixedInstant("2026-05-27T00:00:00Z"), emitter, was429 = true)

        val exhausted = emitter.events.single { it.first == EventType.SANTIMENT_QUOTA_EXHAUSTED }
        assertEquals("120", exhausted.second["retryAfterSeconds"])
        assertEquals("0", exhausted.second["remainingMonth"])
    }

    @Test
    fun `soft-degrade disabled in config never activates`() {
        val disabled = config.copy(santimentSoftDegradeEnabled = false)
        val state = InMemorySantimentQuotaState(disabled)
        val emitter = CapturingEmitter()
        state.update(quotaHeaders(month = 0), fixedInstant("2026-05-27T00:00:00Z"), emitter)
        assertFalse(state.snapshot().softDegradeActive)
        assertTrue(emitter.events.none { it.first == EventType.SANTIMENT_SOFT_DEGRADE_ACTIVATED })
    }
}
