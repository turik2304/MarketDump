package com.marketdump.storage.repository

import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.model.AnalysisResult
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.AnalysisResultsTable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.core.*

private val json = Json { ignoreUnknownKeys = true }

internal class ExposedAnalysisResultRepository : AnalysisResultRepository {

    override suspend fun save(result: AnalysisResult) = dbQuery {
        AnalysisResultsTable.insertIgnore {
            it[analysisId] = result.analysisId
            it[provider] = result.provider
            it[modelId] = result.modelId
            it[timestamp] = result.timestamp
            it[primarySymbol] = result.signals.firstOrNull()?.symbol
            it[confidenceScore] = result.confidenceScore
            it[timeHorizon] = result.timeHorizon.name
            it[payload] = json.encodeToString(result)
        }
        Unit
    }

    override suspend fun findRecent(symbol: String?, limit: Int): List<AnalysisResult> = dbQuery {
        val query = AnalysisResultsTable.selectAll()
        if (symbol != null) {
            query.where { AnalysisResultsTable.primarySymbol eq symbol }
        }
        query.orderBy(AnalysisResultsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { json.decodeFromString<AnalysisResult>(it[AnalysisResultsTable.payload]) }
    }
}
