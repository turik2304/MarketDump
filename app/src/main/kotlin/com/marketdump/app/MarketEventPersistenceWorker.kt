package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.EventBus
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.logging.LoggingContext
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val logger = KotlinLogging.logger {}

/**
 * Subscribes to [EventBus] and persists incoming [MarketEvent]s to the database
 * via [MarketEventRepository] in buffered batches.
 *
 * Batching: collects up to 100 events or waits 200ms between flushes.
 * Retry: 3 attempts with linear backoff (1s, 2s, 3s) for transient DB failures.
 * On persistent failure: logs error and drops the batch — collectors continue unaffected.
 *
 * Phase 3c-telemetry: per-flush telemetry is aggregated rather than emitted per call.
 * Every [AppConfig.telemetryAggregationFlushEvery] flushes (default 100), one summary
 * event with `sampleRate=N` lands in `telemetry_events`. Retry exhaustion remains a
 * full per-event WARN row (rare and high-signal). [stop] calls [FlushAggregator.flushNow]
 * so the last partial bucket isn't lost on shutdown.
 */
internal class MarketEventPersistenceWorker(
    private val eventBus: EventBus,
    private val repository: MarketEventRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val telemetry: TelemetryEventLogger? = null,
    private val config: AppConfig = AppConfig.DEFAULT,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val buffer = Channel<MarketEvent>(capacity = 512)
    private val aggregator = FlushAggregator(
        windowSize = config.telemetryAggregationFlushEvery.coerceAtLeast(1),
        emit = ::emitAggregated,
    )

    fun start() {
        // Collect from EventBus into buffer (Loop 20: supervised; the flush loop below owns the heartbeat,
        // so this sub-loop monitors for silent collector death without touching the persistence heartbeat).
        launchMonitoredJob(
            scope,
            HealthWorkerNames.MARKET_EVENT_PERSISTENCE,
            heartbeat = null,
            telemetry = telemetry,
            extraAttrs = mapOf("subLoop" to "eventbus-collector"),
        ) {
            eventBus.events().collect { event ->
                buffer.send(event)
            }
        }

        // Flush buffer in batches (Loop 20: supervised; this sub-loop owns the persistence heartbeat).
        launchMonitoredJob(
            scope,
            HealthWorkerNames.MARKET_EVENT_PERSISTENCE,
            heartbeat,
            telemetry,
            extraAttrs = mapOf("subLoop" to "buffer-flusher"),
        ) {
            LoggingContext.withContext(LoggingContext.WORKER to HealthWorkerNames.MARKET_EVENT_PERSISTENCE) {
                val batch = mutableListOf<MarketEvent>()
                while (isActive) {
                    // Drain available events (non-blocking)
                    val first = buffer.receiveCatching().getOrNull() ?: continue
                    batch.add(first)
                    while (batch.size < 100) {
                        val next = buffer.tryReceive().getOrNull() ?: break
                        batch.add(next)
                    }

                    heartbeat?.recordAttempt(HealthWorkerNames.MARKET_EVENT_PERSISTENCE)
                    var saved = false
                    var lastError: Throwable? = null
                    for (attempt in 1..3) {
                        // runSuspendCatching rethrows CancellationException, so a shutdown can't be turned into a drop.
                        val err = runSuspendCatching { repository.saveAll(batch) }.exceptionOrNull()
                        if (err == null) {
                            saved = true
                            break
                        }
                        lastError = err
                        logger.warn(err) { "Persist attempt $attempt/3 failed for ${batch.size} events" }
                        if (attempt < 3) delay(1000L * attempt)
                    }
                    if (saved) {
                        heartbeat?.recordSuccess(HealthWorkerNames.MARKET_EVENT_PERSISTENCE)
                        aggregator.recordSuccess(batchSize = batch.size)
                    } else {
                        heartbeat?.recordFailure(
                            HealthWorkerNames.MARKET_EVENT_PERSISTENCE,
                            RuntimeException("drop after 3 attempts (${batch.size} events)"),
                        )
                        logger.error { "Dropping ${batch.size} events after 3 failed attempts" }
                        // Full row — retry exhaustion is rare and high-signal.
                        telemetry?.event(
                            eventType = EventType.PERSISTENCE_RETRY_EXHAUSTED,
                            severity = Severity.WARN,
                            message = "Dropped batch after 3 retries",
                            attrs = mapOf("batchSize" to batch.size.toString()),
                            throwable = lastError,
                        )
                        aggregator.recordFailure(batchSize = batch.size)
                    }
                    batch.clear()

                    // Small delay to allow batching under high volume
                    delay(200)
                }
            }
        }

        logger.info { "MarketEvent persistence worker started" }
    }

    fun stop() {
        // Flush any partial aggregation bucket before cancelling so we don't lose
        // the last <N events of telemetry on shutdown (codex review fix #6 risk).
        aggregator.flushNow()
        scope.cancel()
        buffer.close()
        logger.info { "MarketEvent persistence worker stopped" }
    }

    private fun emitAggregated(snapshot: FlushAggregator.Snapshot) {
        telemetry?.event(
            eventType = EventType.PERSISTENCE_FLUSH,
            severity = Severity.INFO,
            message = "Aggregated persistence flush summary",
            sampleRate = snapshot.count,
            attrs = mapOf(
                "count" to snapshot.count.toString(),
                "errors" to snapshot.errors.toString(),
                "totalBatchSize" to snapshot.totalBatchSize.toString(),
                "meanBatchSize" to "%.2f".format(snapshot.meanBatchSize),
            ),
        )
    }

    /**
     * Lightweight in-memory aggregator for hot-path flush telemetry.
     *
     * Threading: hot path is a single dispatch coroutine, but [flushNow] is called
     * from [stop] on the shutdown hook thread — guard with a lock.
     */
    internal class FlushAggregator(
        private val windowSize: Int,
        private val emit: (Snapshot) -> Unit,
    ) {
        data class Snapshot(
            val count: Int,
            val errors: Int,
            val totalBatchSize: Int,
            val meanBatchSize: Double,
        )

        private val lock = ReentrantLock()
        private var count = 0
        private var errors = 0
        private var totalBatchSize = 0

        fun recordSuccess(batchSize: Int) {
            val toEmit = lock.withLock {
                count++
                totalBatchSize += batchSize
                if (count >= windowSize) snapshotAndReset() else null
            }
            toEmit?.let(emit)
        }

        fun recordFailure(batchSize: Int) {
            val toEmit = lock.withLock {
                count++
                errors++
                totalBatchSize += batchSize
                if (count >= windowSize) snapshotAndReset() else null
            }
            toEmit?.let(emit)
        }

        fun flushNow() {
            val toEmit = lock.withLock { if (count > 0) snapshotAndReset() else null }
            toEmit?.let(emit)
        }

        private fun snapshotAndReset(): Snapshot {
            val s = Snapshot(
                count = count,
                errors = errors,
                totalBatchSize = totalBatchSize,
                meanBatchSize = if (count > 0) totalBatchSize.toDouble() / count else 0.0,
            )
            count = 0
            errors = 0
            totalBatchSize = 0
            return s
        }
    }
}
