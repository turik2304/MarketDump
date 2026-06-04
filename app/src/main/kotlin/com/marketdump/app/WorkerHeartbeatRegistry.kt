package com.marketdump.app

import com.marketdump.core.health.WorkerHeartbeat
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * In-memory heartbeat store per worker (Phase 3b-ops).
 *
 * Loop 20: implements [WorkerHeartbeat] so cross-module workers (e.g. the bybit `PositionReconciler`)
 * can record against the same registry without a reverse module dependency. Workers call
 * [recordStarted] at loop launch, [recordAttempt] at the start of each cycle, and [recordSuccess] or
 * [recordFailure] on exit. [isStale] answers "has this worker missed its expected cadence?" — unknown
 * workers are stale so `/readyz` and `/workerz` fail closed before the first cycle completes.
 */
class WorkerHeartbeatRegistry(
    private val now: () -> Instant = { Clock.System.now() },
) : WorkerHeartbeat {

    data class Record(
        val lastAttemptAt: Instant,
        val lastSuccessAt: Instant?,
        val lastFailureAt: Instant?,
        val lastFailure: String?,
    )

    private val records = ConcurrentHashMap<String, Record>()

    /**
     * Loop 20: a worker's supervised loop has STARTED. Treated as an attempt so the staleness clock
     * starts at boot — daily workers (self-calibration, telemetry-retention) and the analysis warm-up
     * otherwise read as stale until their first real cycle and would false-trip `/workerz` + the watchdog.
     */
    override fun recordStarted(worker: String) = recordAttempt(worker)

    override fun recordAttempt(worker: String) {
        val n = now()
        records.compute(worker) { _, prev ->
            Record(
                lastAttemptAt = n,
                lastSuccessAt = prev?.lastSuccessAt,
                lastFailureAt = prev?.lastFailureAt,
                lastFailure = prev?.lastFailure,
            )
        }
    }

    override fun recordSuccess(worker: String) {
        val n = now()
        records.compute(worker) { _, prev ->
            Record(
                lastAttemptAt = prev?.lastAttemptAt ?: n,
                lastSuccessAt = n,
                lastFailureAt = prev?.lastFailureAt,
                lastFailure = prev?.lastFailure,
            )
        }
    }

    override fun recordFailure(worker: String, error: Throwable) {
        val n = now()
        val msg = error.message?.take(512) ?: error::class.simpleName.orEmpty()
        records.compute(worker) { _, prev ->
            Record(
                lastAttemptAt = prev?.lastAttemptAt ?: n,
                lastSuccessAt = prev?.lastSuccessAt,
                lastFailureAt = n,
                lastFailure = msg,
            )
        }
    }

    fun snapshot(): Map<String, Record> = records.toMap()

    /**
     * A worker is stale if it never attempted or its last attempt is older than [maxAge].
     * Unknown workers are stale so `/readyz`/`/workerz` fail before the first cycle completes.
     */
    fun isStale(worker: String, maxAge: Duration, at: Instant = now()): Boolean {
        val rec = records[worker] ?: return true
        return (at - rec.lastAttemptAt) > maxAge
    }

    /** Seconds since this worker's last attempt, or null if it has never recorded (Loop 20 — /metrics). */
    fun ageSeconds(worker: String, at: Instant = now()): Long? {
        val rec = records[worker] ?: return null
        return (at - rec.lastAttemptAt).inWholeSeconds
    }

    /** Seconds since this worker's last SUCCESS, or null if it has never succeeded (Loop 20 — /metrics). */
    fun successAgeSeconds(worker: String, at: Instant = now()): Long? {
        val last = records[worker]?.lastSuccessAt ?: return null
        return (at - last).inWholeSeconds
    }
}
