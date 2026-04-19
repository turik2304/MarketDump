package com.marketdump.storage.repository

import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.ModelPerformanceTable
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

internal class ExposedModelPerformanceRepository : ModelPerformanceRepository {

    override suspend fun save(snapshot: ModelPerformanceSnapshot) = dbQuery {
        ModelPerformanceTable.upsert(
            ModelPerformanceTable.modelId,
            ModelPerformanceTable.measuredAt,
        ) {
            it[modelId] = snapshot.modelId
            it[provider] = snapshot.provider
            it[hitRate] = snapshot.hitRate
            it[averagePnlPercent] = snapshot.averagePnlPercent
            it[sharpeRatio] = snapshot.sharpeRatio
            it[maxDrawdownPercent] = snapshot.maxDrawdownPercent
            it[measuredAt] = snapshot.measuredAt
            it[trustWeight] = snapshot.trustWeight
            it[sampleCount] = snapshot.sampleCount
        }
        Unit
    }

    override suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot> = dbQuery {
        ModelPerformanceTable.selectAll()
            .where { (ModelPerformanceTable.modelId eq modelId) and (ModelPerformanceTable.measuredAt greaterEq since) }
            .orderBy(ModelPerformanceTable.measuredAt)
            .map { it.toSnapshot() }
    }

    override suspend fun findLatestAll(): List<ModelPerformanceSnapshot> = dbQuery {
        // PostgreSQL DISTINCT ON would be cleaner, but Exposed lacks portable syntax for it.
        // Group-by-then-filter is fine here: model_performance is a small dimension table
        // (one row per modelId per calibration bucket) and this runs at most once per
        // DecisionEngineImpl.evaluate() call.
        ModelPerformanceTable.selectAll()
            .orderBy(ModelPerformanceTable.measuredAt, SortOrder.DESC)
            .map { it.toSnapshot() }
            .groupBy { it.modelId }
            .mapValues { (_, snapshots) -> snapshots.maxByOrNull { it.measuredAt }!! }
            .values
            .toList()
    }

    private fun ResultRow.toSnapshot() = ModelPerformanceSnapshot(
        modelId = this[ModelPerformanceTable.modelId],
        provider = this[ModelPerformanceTable.provider],
        hitRate = this[ModelPerformanceTable.hitRate],
        averagePnlPercent = this[ModelPerformanceTable.averagePnlPercent],
        sharpeRatio = this[ModelPerformanceTable.sharpeRatio],
        maxDrawdownPercent = this[ModelPerformanceTable.maxDrawdownPercent],
        measuredAt = this[ModelPerformanceTable.measuredAt],
        trustWeight = this[ModelPerformanceTable.trustWeight],
        sampleCount = this[ModelPerformanceTable.sampleCount],
    )
}
