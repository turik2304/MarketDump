package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.health.WorkerHeartbeat
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger("com.marketdump.app.WorkerLoop")

/**
 * Loop 20 supervision boundary. After the 2026-06-04 silent-wedge — worker coroutines died inside the
 * post-tick `delay()` with NO log, because the per-cycle try/catch lived INSIDE `runCycleSafe`, not at
 * the loop boundary — every worker loop runs through here so it can NEVER terminate silently.
 *
 * Records a START heartbeat immediately (so daily workers + the analysis warm-up don't read as stale
 * before their first cycle and false-trip `/workerz` + the watchdog), runs the caller's own loop
 * ([block] keeps its existing warm-up / delay-to-midnight / fixed-delay scheduling), and reports
 * termination via a SINGLE guarded [Job.invokeOnCompletion] that classifies the cause and emits exactly
 * one `WORKER_LOOP_TERMINATED` — an intentional `stop()`/shutdown is INFO, anything else is ERROR +
 * a heartbeat failure so `/workerz` and the watchdog see it.
 */
fun launchMonitoredJob(
    scope: CoroutineScope,
    workerName: String,
    heartbeat: WorkerHeartbeat?,
    telemetry: TelemetryEventLogger?,
    extraAttrs: Map<String, String> = emptyMap(),
    block: suspend CoroutineScope.() -> Unit,
): Job {
    heartbeat?.recordStarted(workerName)
    val job = scope.launch(CoroutineName(workerName), block = block)
    val emitted = AtomicBoolean(false)
    job.invokeOnCompletion { cause ->
        // Single authoritative emission — the in-loop code never emits WORKER_LOOP_TERMINATED, so this
        // guarded handler can't double-fire (Codex P1).
        if (!emitted.compareAndSet(false, true)) return@invokeOnCompletion
        // A CancellationException is only INTENTIONAL when the whole worker scope is being torn down
        // (stop()/shutdown cancels the scope → scope.isActive == false). A cancellation while the scope
        // is still active means just THIS job died — the 2026-06-04 silent-death mode (incl. a
        // TimeoutCancellationException escaping the loop) — so it is fatal, not benign (Codex P0).
        val intentionalShutdown = cause is CancellationException && !scope.isActive
        val reason = when {
            intentionalShutdown -> "cancelled"
            cause == null -> "normal" // an infinite loop returning is itself unexpected
            cause is CancellationException -> "cancelled-unexpected"
            else -> "fatal"
        }
        val attrs = buildMap {
            put("worker", workerName)
            put("reason", reason)
            putAll(extraAttrs)
        }
        if (intentionalShutdown) {
            logger.info { "Worker '$workerName' loop stopped (reason=cancelled${attrSuffix(extraAttrs)})" }
            telemetry?.event(
                eventType = EventType.WORKER_LOOP_TERMINATED,
                severity = Severity.INFO,
                message = "Worker loop stopped (intentional)",
                attrs = attrs,
            )
        } else {
            heartbeat?.recordFailure(workerName, cause ?: IllegalStateException("worker loop returned unexpectedly"))
            logger.error(cause) {
                "Worker '$workerName' loop TERMINATED unexpectedly (reason=$reason${attrSuffix(extraAttrs)}) — supervision boundary"
            }
            telemetry?.event(
                eventType = EventType.WORKER_LOOP_TERMINATED,
                severity = Severity.ERROR,
                message = "Worker loop terminated unexpectedly",
                attrs = attrs,
                throwable = cause,
            )
        }
    }
    return job
}

/**
 * Convenience over [launchMonitoredJob] for simple fixed-interval workers: runs [cycle] then waits
 * [intervalMillis] (delay-AFTER-body, matching the existing outcome-reconciliation / nonaction-scoring
 * cadence). Workers with bespoke scheduling (analysis warm-up, daily delay-to-midnight) call
 * [launchMonitoredJob] directly.
 */
fun launchFixedDelayLoop(
    scope: CoroutineScope,
    workerName: String,
    heartbeat: WorkerHeartbeat?,
    telemetry: TelemetryEventLogger?,
    intervalMillis: () -> Long,
    initialDelayMillis: Long = 0L,
    cycle: suspend () -> Unit,
): Job = launchMonitoredJob(scope, workerName, heartbeat, telemetry) {
    if (initialDelayMillis > 0) delay(initialDelayMillis)
    while (isActive) {
        cycle()
        delay(intervalMillis())
    }
}

private fun attrSuffix(extra: Map<String, String>): String =
    if (extra.isEmpty()) "" else ", " + extra.entries.joinToString(", ") { "${it.key}=${it.value}" }
