package com.marketdump.storage.repository

import com.marketdump.core.api.DirectionEvaluationRepository
import com.marketdump.core.model.DirectionEvaluationRecord
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.DirectionEvaluationsTable
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

private val logger = KotlinLogging.logger {}

internal class ExposedDirectionEvaluationRepository : DirectionEvaluationRepository {

    private val json = Json { ignoreUnknownKeys = true }
    private val evidenceSerializer = MapSerializer(String.serializer(), Double.serializer())

    override suspend fun save(record: DirectionEvaluationRecord) = dbQuery {
        DirectionEvaluationsTable.insert {
            it[id] = record.id
            it[cycleId] = record.cycleId
            it[symbol] = record.symbol
            it[evaluatedAt] = record.evaluatedAt
            it[directionSource] = record.directionSource.name
            it[executionMode] = record.executionMode.name
            it[resolvedDirection] = record.resolvedDirection?.name
            it[consideredDirection] = record.consideredDirection?.name
            it[score] = record.score
            it[signalPrice] = record.signalPrice
            it[signalPriceObservedAt] = record.signalPriceObservedAt
            it[variant] = record.variant?.name
            it[reason] = record.reason
            it[evidence] = json.encodeToString(evidenceSerializer, record.evidence)
            it[featureAsOf] = record.featureAsOf
            it[dark] = record.dark
        }
        Unit
    }

    override suspend fun findRecent(limit: Int): List<DirectionEvaluationRecord> = dbQuery {
        DirectionEvaluationsTable.selectAll()
            .orderBy(DirectionEvaluationsTable.evaluatedAt, SortOrder.DESC)
            .limit(limit)
            .map { it.toRecord() }
    }

    private fun ResultRow.toRecord() = DirectionEvaluationRecord(
        id = this[DirectionEvaluationsTable.id],
        cycleId = this[DirectionEvaluationsTable.cycleId],
        symbol = this[DirectionEvaluationsTable.symbol],
        evaluatedAt = this[DirectionEvaluationsTable.evaluatedAt],
        directionSource = DirectionSourceKind.valueOf(this[DirectionEvaluationsTable.directionSource]),
        executionMode = ExecutionMode.valueOf(this[DirectionEvaluationsTable.executionMode]),
        resolvedDirection = this[DirectionEvaluationsTable.resolvedDirection]?.let { SignalDirection.valueOf(it) },
        consideredDirection = this[DirectionEvaluationsTable.consideredDirection]?.let { SignalDirection.valueOf(it) },
        score = this[DirectionEvaluationsTable.score],
        signalPrice = this[DirectionEvaluationsTable.signalPrice],
        signalPriceObservedAt = this[DirectionEvaluationsTable.signalPriceObservedAt],
        variant = this[DirectionEvaluationsTable.variant]?.let { TrendVariant.valueOf(it) },
        reason = this[DirectionEvaluationsTable.reason],
        evidence = runCatching {
            json.decodeFromString(evidenceSerializer, this[DirectionEvaluationsTable.evidence])
        }.getOrElse { e ->
            // Evidence is the Gate-B measurement payload — a corrupt row must degrade LOUDLY,
            // never silently masquerade as slope-missing.
            logger.warn(e) { "Failed to deserialize evidence for direction_evaluation ${this[DirectionEvaluationsTable.id]} — returning empty" }
            emptyMap()
        },
        featureAsOf = this[DirectionEvaluationsTable.featureAsOf],
        dark = this[DirectionEvaluationsTable.dark],
    )
}
