package com.marketdump.app

import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime

private val logger = KotlinLogging.logger {}

/**
 * Daily UTC retention sweep for `telemetry_events` (Phase 3c-telemetry §3c.4).
 *
 * Two-tier sweep:
 * - INFO rows aged > [AppConfig.telemetryRetentionInfoDays] → deleted.
 * - WARN/ERROR rows aged > [AppConfig.telemetryRetentionWarnErrorDays] → deleted.
 *
 * Rationale: INFO is mostly heartbeat/lifecycle noise that loses value fast;
 * WARN/ERROR/fallback rows are the watchdog's primary signal and warrant a
 * longer window for drift analysis.
 *
 * Cadence and idempotency mirror [SelfCalibrationWorker] — delay-to-next-UTC-midnight
 * (not a delay-loop, which would drift). Re-runs are safe; rows already gone are
 * simply zero-deletes.
 */
internal class TelemetryRetentionWorker(
    private val config: AppConfig,
    private val repo: TelemetryEventRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    fun start() {
        if (!config.telemetryDbEnabled) {
            logger.info { "Telemetry retention worker disabled (telemetryDbEnabled=false)" }
            return
        }
        logger.info {
            "Telemetry retention worker started (daily UTC; INFO=${config.telemetryRetentionInfoDays}d, " +
                "WARN/ERROR=${config.telemetryRetentionWarnErrorDays}d)"
        }
        // Loop 20: supervised boundary (telemetry=null — this worker has no TelemetryEventLogger dep).
        launchMonitoredJob(scope, HealthWorkerNames.TELEMETRY_RETENTION, heartbeat, telemetry = null) {
            while (isActive) {
                val now = Clock.System.now()
                val next = nextUtcMidnightAfter(now)
                delay(next - now)
                cycleMutex.withLock { runCycleSafe() }
            }
        }
    }

    fun stop() {
        scope.cancel()
        logger.info { "Telemetry retention worker stopped" }
    }

    internal suspend fun runCycleSafe(asOf: Instant = Clock.System.now()) {
        heartbeat?.recordAttempt(HealthWorkerNames.TELEMETRY_RETENTION)
        runSuspendCatching { runCycle(asOf) }
            .onSuccess { heartbeat?.recordSuccess(HealthWorkerNames.TELEMETRY_RETENTION) }
            .onFailure { e ->
                heartbeat?.recordFailure(HealthWorkerNames.TELEMETRY_RETENTION, e)
                logger.error(e) { "Telemetry retention cycle failed at asOf=$asOf" }
            }
    }

    private suspend fun runCycle(asOf: Instant) {
        val infoCutoff = asOf - config.telemetryRetentionInfoDays.days
        val warnErrorCutoff = asOf - config.telemetryRetentionWarnErrorDays.days

        val infoDeleted = repo.deleteOlderThan(infoCutoff, Severity.INFO)
        // For WARN/ERROR sweep, severityAtMost = ERROR includes everything older than
        // the warn-error cutoff — but INFO older than infoCutoff is already gone, so
        // this effectively deletes WARN/ERROR rows older than warnErrorCutoff plus any
        // residual INFO between (warnErrorCutoff, infoCutoff). Safe: that residual
        // would have been deleted next day anyway.
        val warnErrorDeleted = repo.deleteOlderThan(warnErrorCutoff, Severity.ERROR)

        logger.info {
            "Telemetry retention: deleted INFO=$infoDeleted (cutoff=$infoCutoff), " +
                "WARN/ERROR=$warnErrorDeleted (cutoff=$warnErrorCutoff)"
        }
    }

    private fun nextUtcMidnightAfter(instant: Instant): Instant {
        val tz = TimeZone.UTC
        val today = instant.toLocalDateTime(tz).date
        val tomorrow = today.plus(1, DateTimeUnit.DAY)
        return tomorrow.atStartOfDayIn(tz)
    }
}
