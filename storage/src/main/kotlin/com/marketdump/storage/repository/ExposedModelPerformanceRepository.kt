package com.marketdump.storage.repository

import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.ModelPerformanceTable
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

internal class ExposedModelPerformanceRepository : ModelPerformanceRepository {

    override suspend fun save(snapshot: ModelPerformanceSnapshot) = dbQuery {
        ModelPerformanceTable.insert {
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
