package com.marketdump.core.model.telemetry

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Durable structured telemetry event (Phase 3c-telemetry).
 *
 * Persisted to `telemetry_events` AND emitted as a logstash-encoded log line so
 * the Phase 3d watchdog can query SQL or read JSONL files interchangeably.
 *
 * Scope rule: only high-signal events go here. Per-decision facts stay in
 * `decisions`/`decision_outcomes`/`analysis_results`/`ai_call_audits`. Hot-path
 * events are aggregated (one row per N flushes with [sampleRate]=N), never
 * emitted one-per-event.
 *
 * @property attrs Typed Map<String,String> rather than Map<String,Any?> so the
 *   row is `kotlinx.serialization`-friendly and consistent with the existing
 *   JSONB columns. Numeric values are stringified at the call site.
 * @property sampleRate 1 = full event; N > 1 = aggregated row covering N
 *   underlying hot-path events (see `MarketEventPersistenceWorker`).
 */
@Serializable
data class TelemetryEvent(
    val id: String,
    val timestamp: Instant,
    val severity: Severity,
    val eventType: String,
    val module: String,
    val loggerName: String,
    val workerName: String?,
    val cycleId: String?,
    val decisionId: String?,
    val symbol: String?,
    val provider: String?,
    val modelId: String?,
    val message: String,
    val attrs: Map<String, String> = emptyMap(),
    val sampleRate: Int = 1,
    val stack: String? = null,
)

enum class Severity {
    INFO,
    WARN,
    ERROR,
    ;

    companion object {
        fun fromOrdinalAtMost(s: Severity): Set<Severity> =
            values().filter { it.ordinal <= s.ordinal }.toSet()
    }
}
