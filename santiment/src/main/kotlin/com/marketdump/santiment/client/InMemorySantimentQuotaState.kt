package com.marketdump.santiment.client

import com.marketdump.core.api.SantimentQuotaSnapshot
import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.config.AppConfig
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.ktor.http.Headers
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

private val logger = KotlinLogging.logger {}
private val PRESSURE_DEDUP_WINDOW = 1.hours

/**
 * In-memory implementation of [SantimentQuotaState] backed by an [AtomicReference]
 * snapshot updated from Santiment response headers. Never increments locally:
 * Santiment's server-side counting is authoritative.
 *
 * Soft-degrade latches on for the rest of the UTC month once activated; it cannot
 * flip back early even if a later response somehow reports higher remaining. The
 * latch resets at the next UTC month boundary. This prevents flicker around the
 * threshold and matches the operational intent — degrade only ever rate-limits us
 * down, never up, within a billing month.
 *
 * Headers parsed (per https://academy.santiment.net/sanapi/rate-limits/):
 *   x-ratelimit-remaining-{minute,hour,month}
 *   x-ratelimit-reset-{minute,hour,month}   (seconds-until-reset)
 *   retry-after                              (seconds)
 */
internal class InMemorySantimentQuotaState(
    private val config: AppConfig,
) : SantimentQuotaState {

    private val current = AtomicReference(SantimentQuotaSnapshot.EMPTY)
    private val lastPressureEventAt = AtomicReference<Instant?>(null)
    private val softDegradeMonth = AtomicReference<Int?>(null) // month-of-year when degrade latched on
    private val lastExhaustedMonth = AtomicReference<Int?>(null) // dedup SANTIMENT_QUOTA_EXHAUSTED to ≤1/UTC month

    override fun snapshot(): SantimentQuotaSnapshot = current.get()

    /**
     * Update snapshot from a Santiment response. Safe to call from any thread.
     * Telemetry emission is best-effort — caller may pass null.
     */
    fun update(
        headers: Headers,
        now: Instant = Clock.System.now(),
        telemetry: TelemetryEmitter? = null,
        was429: Boolean = false,
    ) {
        try {
            applyHeaders(headers, now, telemetry, was429)
        } catch (e: Exception) {
            logger.warn(e) { "Santiment quota header parse failed; snapshot unchanged" }
        }
    }

    private fun applyHeaders(
        headers: Headers,
        now: Instant,
        telemetry: TelemetryEmitter?,
        was429: Boolean,
    ) {
        val remainingMinute = parseInt(headers["x-ratelimit-remaining-minute"])
        val remainingHour = parseInt(headers["x-ratelimit-remaining-hour"])
        val remainingMonth = parseInt(headers["x-ratelimit-remaining-month"])
        val resetMinute = parseResetSeconds(headers["x-ratelimit-reset-minute"], now)
        val resetHour = parseResetSeconds(headers["x-ratelimit-reset-hour"], now)
        val resetMonth = parseResetSeconds(headers["x-ratelimit-reset-month"], now)
        val retryAfter = parseInt(headers["retry-after"])?.seconds

        val previous = current.get()
        val degradeLatchMonth = softDegradeMonth.get()
        val currentMonth = now.toUtcMonthOrdinal()

        // Reset the latch if a new UTC month has begun.
        val latchedThisMonth = degradeLatchMonth != null && degradeLatchMonth == currentMonth
        val alreadyActive = previous.softDegradeActive && latchedThisMonth

        val shouldActivate = !alreadyActive &&
            config.santimentSoftDegradeEnabled &&
            remainingMonth != null &&
            (config.santimentMonthlyQuotaLimit - remainingMonth) >= config.santimentSoftDegradeThreshold

        val nextDegradeActive = alreadyActive || shouldActivate
        // Only fire DEACTIVATED on a real month rollover that is NOT immediately
        // followed by re-activation. Otherwise we'd clear the latch we're about
        // to set, producing duplicate transitions on the next response.
        val isMonthRollover = previous.softDegradeActive && !latchedThisMonth
        val degradeJustDeactivated = isMonthRollover && !shouldActivate

        val updated = SantimentQuotaSnapshot(
            remainingMonth = remainingMonth,
            remainingHour = remainingHour,
            remainingMinute = remainingMinute,
            resetMonth = resetMonth,
            resetHour = resetHour,
            resetMinute = resetMinute,
            retryAfter = retryAfter,
            softDegradeActive = nextDegradeActive,
            updatedAt = now,
        )
        current.set(updated)

        if (shouldActivate) {
            softDegradeMonth.set(currentMonth)
            telemetry?.event(
                eventType = EventType.SANTIMENT_SOFT_DEGRADE_ACTIVATED,
                severity = Severity.WARN,
                message = "Santiment monthly call threshold reached; HOURLY polling cadence " +
                    "will downgrade to FOUR_HOURLY for the rest of the UTC month",
                attrs = mapOf(
                    "remainingMonth" to remainingMonth.toString(),
                    "monthlyQuotaLimit" to config.santimentMonthlyQuotaLimit.toString(),
                    "softDegradeThreshold" to config.santimentSoftDegradeThreshold.toString(),
                ),
            )
        }

        if (degradeJustDeactivated) {
            softDegradeMonth.set(null)
            telemetry?.event(
                eventType = EventType.SANTIMENT_SOFT_DEGRADE_DEACTIVATED,
                severity = Severity.INFO,
                message = "Santiment soft-degrade reset on UTC month rollover",
                attrs = mapOf("remainingMonth" to (remainingMonth?.toString() ?: "")),
            )
        }

        // Pressure warning — independent of degrade latch.
        if (remainingMonth != null && remainingMonth < config.santimentQuotaPressureThreshold) {
            val last = lastPressureEventAt.get()
            if (last == null || now - last >= PRESSURE_DEDUP_WINDOW) {
                lastPressureEventAt.set(now)
                telemetry?.event(
                    eventType = EventType.SANTIMENT_QUOTA_PRESSURE,
                    severity = Severity.WARN,
                    message = "Santiment monthly quota nearly exhausted",
                    attrs = mapOf(
                        "remainingMonth" to remainingMonth.toString(),
                        "pressureThreshold" to config.santimentQuotaPressureThreshold.toString(),
                    ),
                )
            }
        }

        if (was429) {
            // Dedup to ≤1 ERROR row per UTC month — otherwise every poll/asset can
            // persist another row and the alert channel becomes useless during an
            // outage. compareAndSet is required because update() is called from
            // multiple PollingFrequency jobs concurrently — two simultaneous 429s
            // would both pass a get-then-set check.
            val prevExhausted = lastExhaustedMonth.get()
            val wonRace = prevExhausted != currentMonth &&
                lastExhaustedMonth.compareAndSet(prevExhausted, currentMonth)
            if (wonRace) {
                telemetry?.event(
                    eventType = EventType.SANTIMENT_QUOTA_EXHAUSTED,
                    severity = Severity.ERROR,
                    message = "Santiment returned 429; monthly or hourly quota exhausted",
                    attrs = buildMap {
                        if (remainingMonth != null) put("remainingMonth", remainingMonth.toString())
                        if (remainingHour != null) put("remainingHour", remainingHour.toString())
                        if (retryAfter != null) put("retryAfterSeconds", retryAfter.inWholeSeconds.toString())
                    },
                )
            }
        }
    }

    private fun parseInt(value: String?): Int? = value?.trim()?.toIntOrNull()

    private fun parseResetSeconds(value: String?, now: Instant): Instant? {
        val seconds = parseInt(value) ?: return null
        return now + seconds.seconds
    }

    /** UTC month ordinal in the form (year * 12 + month) so wraparound across years is monotonic. */
    private fun Instant.toUtcMonthOrdinal(): Int {
        val ldt = toLocalDateTime(TimeZone.UTC)
        return ldt.year * 12 + ldt.month.number
    }

    private val Month.number: Int get() = ordinal + 1
}
