package com.marketdump.core.health

/**
 * Minimal worker-liveness recording port (Loop 20).
 *
 * Lives in `core` so workers in any module (app workers, bybit `PositionReconciler`) can record
 * heartbeats against the single app-side registry without a reverse module dependency. The query
 * side (staleness, ages, snapshot) stays on the concrete app `WorkerHeartbeatRegistry`, consumed by
 * `WorkerHealthPolicy` / `HealthHttpServer` / `WorkerLivenessWatchdog`.
 */
interface WorkerHeartbeat {
    /**
     * Record that a worker's supervised loop has STARTED. Sets the staleness clock at boot so daily
     * workers (self-calibration, telemetry-retention) and the analysis warm-up do not read as stale
     * before their first real cycle — which would otherwise false-trip `/workerz` and the watchdog.
     */
    fun recordStarted(worker: String)

    fun recordAttempt(worker: String)

    fun recordSuccess(worker: String)

    fun recordFailure(worker: String, error: Throwable)
}
