package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.json.jsonb

/**
 * Structured telemetry events (Phase 3c-telemetry §3c.3).
 *
 * Scope rule: high-signal events only. Per-decision facts live in
 * `decisions`/`decision_outcomes`/`ai_call_audits`. Hot-path events are
 * aggregated (one row per N flushes with [sampleRate]=N).
 *
 * `event_type` is a free-form `varchar` (not enum-mapped) so the watchdog can
 * scan new types without schema migration when new event kinds land.
 *
 * Anti-loop reservation: `worker_name = "watchdog"` is filtered out of the
 * watchdog's own analysis input. Honor this contract from any future worker.
 */
internal object TelemetryEventsTable : Table("telemetry_events") {
    val id = varchar("id", 64)
    val timestamp = timestamp("timestamp")
    val severity = varchar("severity", 8)
    val eventType = varchar("event_type", 48)
    val module = varchar("module", 32)
    val loggerName = varchar("logger_name", 128)
    val workerName = varchar("worker_name", 64).nullable()
    val cycleId = varchar("cycle_id", 64).nullable()
    val decisionId = varchar("decision_id", 64).nullable()
    val symbol = varchar("symbol", 16).nullable()
    val provider = varchar("provider", 32).nullable()
    val modelId = varchar("model_id", 64).nullable()
    val message = text("message")
    val attrs = jsonb("attrs", { it }, { it })
    val sampleRate = integer("sample_rate").default(1)
    val stack = text("stack").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, timestamp)
        index(false, severity, timestamp)
        index(false, eventType, timestamp)
        index(false, workerName, timestamp)
        index(false, cycleId)
        index(false, decisionId)
        index(false, symbol, timestamp)
    }
}
