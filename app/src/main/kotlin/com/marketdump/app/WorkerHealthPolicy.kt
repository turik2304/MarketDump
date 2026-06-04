package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.health.HealthWorkerNames
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Config-aware worker-liveness policy (Loop 20). Single source of truth for {which workers are enabled,
 * their staleness thresholds, which are watchdog-critical}, consumed by `/workerz`, `/readyz`, and the
 * [WorkerLivenessWatchdog] — so threshold maps are never duplicated.
 *
 * A DISABLED worker (`analysisEnabled`/`selfCalibrationEnabled`/`telemetryDbEnabled`=false) is EXCLUDED:
 * its never-started heartbeat would otherwise read as permanently stale and either 503 readiness forever
 * or false-trip the watchdog into `exitProcess`. `nonaction-scoring` is always excluded (eval-only).
 */
class WorkerHealthPolicy(private val config: AppConfig) {

    data class WorkerSpec(val name: String, val threshold: Duration, val critical: Boolean)

    /** Enabled workers with staleness thresholds + watchdog-criticality. Thresholds tolerate each
     *  worker's legitimate cadence (analysis interval, daily workers, the 2-min warm-up). */
    fun monitoredWorkers(): List<WorkerSpec> = buildList {
        // Always-on hot path (no enable flag).
        add(WorkerSpec(HealthWorkerNames.MARKET_EVENT_PERSISTENCE, 5.minutes, critical = true))
        // Critical per spec: a silently-dead OR never-started reconciler must self-heal (it owns orphan
        // recovery + the emergency stop-loss). Safe from a Bybit-outage restart-storm because the watchdog
        // keys on LIVENESS (last-attempt age) and reconcileOnce records an attempt every cycle even when the
        // Bybit call fails — so a Bybit outage keeps it "fresh"; only a dead/never-started loop trips it
        // (incl. when the Bybit collector fails to start in degraded mode → exit→restart recovers).
        add(WorkerSpec(HealthWorkerNames.POSITION_RECONCILER, 6.minutes, critical = true)) // 5-min cadence + slack
        if (config.analysisEnabled) {
            add(WorkerSpec(HealthWorkerNames.ANALYSIS_CYCLE, 12.hours, critical = true))
        }
        if (config.outcomeReconciliationEnabled) {
            add(WorkerSpec(HealthWorkerNames.OUTCOME_RECONCILIATION, 6.minutes, critical = true))
        }
        // Daily workers are critical too (spec): comprehensive self-heal — NO monitored worker may die
        // silently+unrecovered. The 36h threshold (>> the ~24h cadence) + liveness keying means a restart
        // fires only on a genuinely DEAD/hung loop, never on a failing-but-looping one (it records an
        // attempt each daily cycle). Only eval-only nonaction-scoring is left out of the watchdog entirely.
        if (config.selfCalibrationEnabled) {
            add(WorkerSpec(HealthWorkerNames.SELF_CALIBRATION, 36.hours, critical = true))
        }
        if (config.telemetryDbEnabled) {
            add(WorkerSpec(HealthWorkerNames.TELEMETRY_RETENTION, 36.hours, critical = true))
        }
        // nonaction-scoring: deliberately excluded (eval-only — must not gate readiness or the watchdog).
    }

    /** Workers `/readyz` and `/workerz` gate on (all enabled monitored workers). */
    fun readinessWorkers(): List<WorkerSpec> = monitoredWorkers()

    /** Workers whose staleness triggers the watchdog's `exitProcess` (fast hot-path + analysis). */
    fun criticalWorkers(): List<WorkerSpec> = monitoredWorkers().filter { it.critical }
}
