package com.marketdump.app.logging

import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.logstash.logback.marker.Markers
import org.slf4j.LoggerFactory
import org.slf4j.MDC

// Use SLF4J directly: logstash markers (LogstashMarker : org.slf4j.Marker) need the
// raw SLF4J API. kotlin-logging 8.x has its own Marker type that isn't a drop-in.
private val logger = LoggerFactory.getLogger(TelemetryEventLogger::class.java)
private val persistFailureLogger = LoggerFactory.getLogger("${TelemetryEventLogger::class.java.name}.persistence")

/**
 * Structured telemetry event sink (Phase 3c-telemetry §3c.4).
 *
 * Triple-write per call:
 *   1. Logstash-marker log line at the configured severity (MDC attaches automatically
 *      via logback `LogstashEncoder` configuration; the marker contributes [eventType]
 *      + [attrs] as top-level JSON fields).
 *   2. Push to [RecentEventRingBuffer] when severity is WARN/ERROR — so `/status` can
 *      surface them without touching the DB (codex review fix #3).
 *   3. Fire-and-forget DB persistence on [telemetryScope] — drained at app shutdown
 *      with a 5-second timeout so critical events aren't lost mid-write (codex fix #5).
 *
 * Module placement: this class lives in `app/`, not `core/`, because it depends on
 * kotlin-logging and `logstash-logback-encoder` — both runtime-shaped deps that
 * would pollute `core`'s slim interface-only surface.
 *
 * @property repo persistence sink (typically `ExposedTelemetryEventRepository`)
 * @property telemetryScope app-owned `SupervisorJob + IO` scope; cancelled on shutdown
 * @property recentBuffer in-memory ring read by `HealthHttpServer.handleStatus()`
 * @property module the calling module name (e.g. "app", "strategy", "bybit") — stamped
 *   into [TelemetryEvent.module] for the watchdog's per-module rollups.
 */
class TelemetryEventLogger(
    private val repo: TelemetryEventRepository,
    private val telemetryScope: CoroutineScope,
    private val recentBuffer: RecentEventRingBuffer,
    private val module: String = "app",
) : TelemetryEmitter {

    /** Convenience overload used by app-layer callers that want to override MDC-derived fields. */
    @OptIn(ExperimentalUuidApi::class)
    fun event(
        eventType: String,
        severity: Severity,
        message: String,
        attrs: Map<String, String> = emptyMap(),
        throwable: Throwable? = null,
        sampleRate: Int = 1,
        workerName: String? = MDC.get("worker"),
        cycleId: String? = MDC.get("cycleId"),
        decisionId: String? = MDC.get("decisionId"),
        symbol: String? = MDC.get("symbol"),
        provider: String? = MDC.get("provider"),
        modelId: String? = MDC.get("modelId"),
    ) {
        // 1. Structured log line via logstash marker (raw SLF4J API).
        val markerAttrs = attrs + mapOf(
            "eventType" to eventType,
            "sampleRate" to sampleRate.toString(),
        )
        val marker = Markers.appendEntries(markerAttrs)
        when (severity) {
            Severity.INFO -> logger.info(marker, message, throwable)
            Severity.WARN -> logger.warn(marker, message, throwable)
            Severity.ERROR -> logger.error(marker, message, throwable)
        }

        // 2. Build the durable event
        val event = TelemetryEvent(
            id = Uuid.random().toString(),
            timestamp = Clock.System.now(),
            severity = severity,
            eventType = eventType,
            module = module,
            loggerName = TelemetryEventLogger::class.java.name,
            workerName = workerName,
            cycleId = cycleId,
            decisionId = decisionId,
            symbol = symbol,
            provider = provider,
            modelId = modelId,
            message = message,
            attrs = attrs,
            sampleRate = sampleRate,
            stack = throwable?.let { stackOf(it) },
        )

        // 3. Ring buffer — WARN/ERROR only (INFO would push warns out before /status reads)
        if (severity != Severity.INFO) {
            recentBuffer.push(event)
        }

        // 4. DB persistence on the drained scope. Errors here must not crash the caller.
        telemetryScope.launch {
            runCatching { repo.save(event) }
                .onFailure { persistFailureLogger.warn("Failed to persist telemetry event {}", eventType, it) }
        }
    }

    /**
     * [TelemetryEmitter] entry point used by non-app modules through `core`.
     * Delegates to the MDC-aware overload above.
     */
    override fun event(
        eventType: String,
        severity: Severity,
        message: String,
        attrs: Map<String, String>,
        throwable: Throwable?,
        sampleRate: Int,
    ) {
        event(
            eventType = eventType,
            severity = severity,
            message = message,
            attrs = attrs,
            throwable = throwable,
            sampleRate = sampleRate,
            workerName = MDC.get("worker"),
            cycleId = MDC.get("cycleId"),
            decisionId = MDC.get("decisionId"),
            symbol = MDC.get("symbol"),
            provider = MDC.get("provider"),
            modelId = MDC.get("modelId"),
        )
    }

    private fun stackOf(throwable: Throwable): String =
        throwable.stackTraceToString().take(MAX_STACK_BYTES)

    companion object {
        // 16 KB cap on stack traces to keep JSONB row size sane (plan risks §3c).
        private const val MAX_STACK_BYTES = 16_384
    }
}
