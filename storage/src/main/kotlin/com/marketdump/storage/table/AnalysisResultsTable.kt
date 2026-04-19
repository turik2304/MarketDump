package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.json.jsonb
import org.jetbrains.exposed.v1.datetime.timestamp

internal object AnalysisResultsTable : Table("analysis_results") {
    val analysisId = varchar("analysis_id", 64)
    val provider = varchar("provider", 32)
    val modelId = varchar("model_id", 64)
    val timestamp = timestamp("timestamp")
    val primarySymbol = varchar("primary_symbol", 32).nullable()
    val confidenceScore = double("confidence_score")
    val timeHorizon = varchar("time_horizon", 16)
    val cycleId = varchar("cycle_id", 64).nullable()
    val payload = jsonb("payload", { it }, { it })

    override val primaryKey = PrimaryKey(analysisId)

    init {
        index(false, timestamp)
        index(false, primarySymbol, timestamp)
        index(false, cycleId)
    }
}
