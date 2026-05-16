package com.marketdump.storage.repository

import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.TelemetryEventsTable
import kotlin.time.Instant
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll

internal class ExposedTelemetryEventRepository : TelemetryEventRepository {

    private val attrsSerializer = MapSerializer(String.serializer(), String.serializer())

    override suspend fun save(event: TelemetryEvent) = dbQuery {
        TelemetryEventsTable.insertIgnore {
            it[id] = event.id
            it[timestamp] = event.timestamp
            it[severity] = event.severity.name
            it[eventType] = event.eventType
            it[module] = event.module
            it[loggerName] = event.loggerName
            it[workerName] = event.workerName
            it[cycleId] = event.cycleId
            it[decisionId] = event.decisionId
            it[symbol] = event.symbol
            it[provider] = event.provider
            it[modelId] = event.modelId
            it[message] = event.message
            it[attrs] = Json.encodeToString(attrsSerializer, event.attrs)
            it[sampleRate] = event.sampleRate
            it[stack] = event.stack
        }
        Unit
    }

    override suspend fun findRecent(
        since: Instant,
        severity: Severity?,
        worker: String?,
        eventType: String?,
        limit: Int,
    ): List<TelemetryEvent> = dbQuery {
        TelemetryEventsTable
            .selectAll()
            .where {
                val base = TelemetryEventsTable.timestamp greaterEq since
                var expr: Op<Boolean> = base
                if (severity != null) {
                    expr = expr and (TelemetryEventsTable.severity eq severity.name)
                }
                if (worker != null) {
                    expr = expr and (TelemetryEventsTable.workerName eq worker)
                }
                if (eventType != null) {
                    expr = expr and (TelemetryEventsTable.eventType eq eventType)
                }
                expr
            }
            .orderBy(TelemetryEventsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { it.toTelemetryEvent() }
    }

    override suspend fun deleteOlderThan(cutoff: Instant, severityAtMost: Severity?): Int = dbQuery {
        TelemetryEventsTable.deleteWhere {
            val olderClause = TelemetryEventsTable.timestamp less cutoff
            if (severityAtMost != null) {
                val allowed = Severity.fromOrdinalAtMost(severityAtMost).map { it.name }
                olderClause and (TelemetryEventsTable.severity inList allowed)
            } else {
                olderClause
            }
        }
    }

    private fun ResultRow.toTelemetryEvent(): TelemetryEvent {
        val attrsJson = this[TelemetryEventsTable.attrs]
        val attrs = runCatching { Json.decodeFromString(attrsSerializer, attrsJson) }
            .getOrDefault(emptyMap())
        return TelemetryEvent(
            id = this[TelemetryEventsTable.id],
            timestamp = this[TelemetryEventsTable.timestamp],
            severity = Severity.valueOf(this[TelemetryEventsTable.severity]),
            eventType = this[TelemetryEventsTable.eventType],
            module = this[TelemetryEventsTable.module],
            loggerName = this[TelemetryEventsTable.loggerName],
            workerName = this[TelemetryEventsTable.workerName],
            cycleId = this[TelemetryEventsTable.cycleId],
            decisionId = this[TelemetryEventsTable.decisionId],
            symbol = this[TelemetryEventsTable.symbol],
            provider = this[TelemetryEventsTable.provider],
            modelId = this[TelemetryEventsTable.modelId],
            message = this[TelemetryEventsTable.message],
            attrs = attrs,
            sampleRate = this[TelemetryEventsTable.sampleRate],
            stack = this[TelemetryEventsTable.stack],
        )
    }
}
