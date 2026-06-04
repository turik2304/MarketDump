package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val logger = KotlinLogging.logger {}

/**
 * Loop 20 self-healing watchdog. After the 2026-06-04 silent-wedge (periodic workers' coroutines died
 * unobserved while `/healthz` stayed green so Docker never restarted the container, ~3 h stalled), this
 * periodically checks critical-worker liveness via [WorkerHeartbeatRegistry]. If a critical worker is
 * stale beyond its [WorkerHealthPolicy] threshold for N consecutive checks (after a startup grace), it
 * logs `WORKER_STALE_FATAL` and `exitProcess(1)` so the container restart policy recovers — Docker
 * health alone does NOT restart a container. Keyed on the fast workers (outcome-reconciliation 6 m,
 * persistence/position-reconciler 5-6 m), this would have auto-recovered that outage in ~6 min.
 *
 * [exit] and [clock] are injectable for tests; [exiting] makes the exit one-shot so it can't race the
 * JVM shutdown hook or a second stale worker.
 */
internal class WorkerLivenessWatchdog(
    private val config: AppConfig,
    private val heartbeat: WorkerHeartbeatRegistry,
    private val policy: WorkerHealthPolicy,
    private val telemetry: TelemetryEventLogger? = null,
    private val clock: () -> Instant = { Clock.System.now() },
    private val exit: (Int) -> Unit = { exitProcess(it) },
    // Injectable for tests; in prod resolved from config.workerMonitorUrl (null = no external dead-man's switch).
    private val monitorPinger: (suspend () -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val exiting = AtomicBoolean(false)
    // ConcurrentHashMap: only the single watchdog coroutine writes in prod, but checkOnce is internal
    // (tests) — concurrent-safe by construction removes any doubt (Codex conventions review).
    private val consecutiveStale = ConcurrentHashMap<String, Int>()
    private val pinger: (suspend () -> Unit)? = monitorPinger ?: realMonitorPinger()

    fun start() {
        if (!config.workerWatchdogEnabled) {
            logger.info { "Worker liveness watchdog disabled (workerWatchdogEnabled=false)" }
            return
        }
        val intervalMs = config.workerWatchdogIntervalSeconds * 1_000
        val graceMs = config.workerWatchdogStartupGraceSeconds * 1_000
        val startedAt = clock()
        logger.info {
            "Worker liveness watchdog started (interval=${config.workerWatchdogIntervalSeconds}s, " +
                "grace=${config.workerWatchdogStartupGraceSeconds}s, exitOnStale=${config.workerWatchdogExitOnStale}, " +
                "critical=${policy.criticalWorkers().map { it.name }})"
        }
        telemetry?.event(
            eventType = EventType.WORKER_WATCHDOG_STARTED,
            severity = Severity.INFO,
            message = "Worker liveness watchdog started",
            attrs = mapOf(
                "intervalSeconds" to config.workerWatchdogIntervalSeconds.toString(),
                "graceSeconds" to config.workerWatchdogStartupGraceSeconds.toString(),
                "exitOnStale" to config.workerWatchdogExitOnStale.toString(),
            ),
        )
        // The watchdog's own loop is supervised too — if it dies, WORKER_LOOP_TERMINATED fires (we can't
        // self-restart, but the death is at least never silent).
        launchMonitoredJob(scope, "worker-watchdog", heartbeat = null, telemetry = telemetry) {
            while (isActive) {
                delay(intervalMs)
                val now = clock()
                if ((now - startedAt).inWholeMilliseconds < graceMs) continue // startup grace
                tick(now)
            }
        }
    }

    /** One watchdog tick: staleness sweep, then the dead-man's-switch ping while healthy. Internal for tests. */
    internal suspend fun tick(now: Instant = clock()) {
        val allFresh = checkOnce(now)
        // Decision 11: ping the external monitor ONLY while all critical workers are fresh; when they go
        // stale the pings stop and the external monitor escalates (off entirely unless workerMonitorUrl set).
        if (allFresh) pinger?.invoke()
    }

    /**
     * One staleness sweep over critical workers. Internal for tests. Fires at most one [exit].
     * @return true when every critical worker is fresh (gates the dead-man's-switch ping).
     */
    internal fun checkOnce(now: Instant = clock()): Boolean {
        var allFresh = true
        for (spec in policy.criticalWorkers()) {
            // Fail-closed (spec): an unknown/never-recorded critical worker counts as stale too — e.g. a
            // position-reconciler that never started because the Bybit collector failed in degraded mode →
            // exit→restart self-heals it. An unwired heartbeat can't cause a benign exit-loop here because
            // DI binds WorkerHeartbeat non-optionally (a missing binding fails FAST at boot instead). The
            // startup grace covers the legitimate not-yet-started window at boot.
            if (heartbeat.isStale(spec.name, spec.threshold, now)) {
                allFresh = false
                val n = (consecutiveStale[spec.name] ?: 0) + 1
                consecutiveStale[spec.name] = n
                logger.warn {
                    "Watchdog: critical worker '${spec.name}' STALE (> ${spec.threshold.inWholeSeconds}s) " +
                        "[$n/$STALE_CONFIRM_CHECKS]"
                }
                if (n >= STALE_CONFIRM_CHECKS) {
                    fire(spec.name, spec.threshold.inWholeSeconds)
                    return false
                }
            } else {
                consecutiveStale[spec.name] = 0
            }
        }
        return allFresh
    }

    private fun fire(worker: String, thresholdSeconds: Long) {
        // First caller wins — guards against racing the JVM shutdown hook or a second stale worker.
        if (!exiting.compareAndSet(false, true)) return
        logger.error {
            "Watchdog FATAL: critical worker '$worker' stale > ${thresholdSeconds}s — exitProcess(1) for container restart"
        }
        telemetry?.event(
            eventType = EventType.WORKER_STALE_FATAL,
            severity = Severity.ERROR,
            message = "Critical worker stale — exiting for container restart",
            attrs = mapOf("worker" to worker, "thresholdSeconds" to thresholdSeconds.toString()),
        )
        if (config.workerWatchdogExitOnStale) exit(1)
    }

    fun stop() {
        // Claim the one-shot exit guard BEFORE cancelling so an in-flight checkOnce()/fire() can't
        // exitProcess(1) during an intentional shutdown (spec race guard, Codex P0).
        exiting.set(true)
        scope.cancel()
    }

    /** Build the prod dead-man's-switch pinger from config, or null when no URL is configured. */
    private fun realMonitorPinger(): (suspend () -> Unit)? {
        val url = config.workerMonitorUrl ?: return null
        // Wrap the WHOLE request build: both URI.create AND HttpRequest.newBuilder can throw on a bad URL
        // (e.g. "foo", or an unsupported scheme). The dead-man's switch is optional, so a typo must DISABLE
        // it with a log — never crash boot (this singleton is resolved during startup). (Codex P1.)
        val request = runSuspendCatching {
            HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(5)).GET().build()
        }.getOrElse {
            logger.error { "Invalid workerMonitorUrl (${redactUrl(url)}) — dead-man's-switch ping disabled" }
            return null
        }
        val client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build()
        logger.info { "Worker dead-man's-switch ping enabled → ${redactUrl(url)} (on every all-fresh watchdog tick)" }
        return { pingMonitor(client, request, url) }
    }

    private suspend fun pingMonitor(client: HttpClient, request: HttpRequest, url: String) {
        // Best-effort: the external monitor escalates when these pings STOP, so a failed ping is only
        // logged. runSuspendCatching rethrows CancellationException + lets Error propagate; IO off the
        // watchdog's Default thread.
        runSuspendCatching {
            withContext(Dispatchers.IO) { client.send(request, HttpResponse.BodyHandlers.discarding()) }
        }.onFailure { logger.warn { "Worker monitor ping to ${redactUrl(url)} failed: ${it.message}" } }
    }

    /** Host only — heartbeat URLs commonly embed a secret token/UUID in the path/query, never log the full URL. */
    private fun redactUrl(url: String): String =
        runSuspendCatching { URI.create(url).host ?: "[redacted]" }.getOrDefault("[redacted]")

    private companion object {
        const val STALE_CONFIRM_CHECKS = 2 // N consecutive stale sweeps before exiting (avoids a transient blip)
    }
}
