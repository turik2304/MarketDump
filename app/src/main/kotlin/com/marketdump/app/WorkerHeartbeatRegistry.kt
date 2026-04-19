package com.marketdump.app

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * In-memory heartbeat store per worker (Phase 3b-ops).
 *
 * Workers call [recordAttempt] at the start of each cycle and [recordSuccess]
 * or [recordFailure] on exit. [isStale] answers "has this worker missed its
 * expected cadence?" — unknown workers are stale so `/readyz` fails closed
 * before the first cycle completes rather than flashing green prematurely.
 */
class WorkerHeartbeatRegistry(
    private val now: () -> Instant = { Clock.System.now() },
) {

    data class Record(
        val lastAttemptAt: Instant,
        val lastSuccessAt: Instant?,
        val lastFailureAt: Instant?,
        val lastFailure: String?,
    )

    private val records = ConcurrentHashMap<String, Record>()

    fun recordAttempt(worker: String) {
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

    fun recordSuccess(worker: String) {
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

    fun recordFailure(worker: String, error: Throwable) {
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
     * Unknown workers are stale so `/readyz` fails before the first cycle completes.
     */
    fun isStale(worker: String, maxAge: Duration, at: Instant = now()): Boolean {
        val rec = records[worker] ?: return true
        return (at - rec.lastAttemptAt) > maxAge
    }
}
