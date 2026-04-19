package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

internal object ModelPerformanceTable : Table("model_performance") {
    val id = integer("id").autoIncrement()
    val modelId = varchar("model_id", 64)
    val provider = varchar("provider", 32)
    val hitRate = double("hit_rate")
    val averagePnlPercent = double("average_pnl_percent")
    val sharpeRatio = double("sharpe_ratio").nullable()
    val maxDrawdownPercent = double("max_drawdown_percent").nullable()
    val measuredAt = timestamp("measured_at")
    val trustWeight = double("trust_weight").default(1.0)
    val sampleCount = integer("sample_count").default(0)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex("ux_model_performance_model_measured", modelId, measuredAt)
    }
}
