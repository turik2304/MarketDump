package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

internal object SignalCalibrationsTable : Table("signal_calibrations") {
    val signalType = varchar("signal_type", 64)
    val baseConfidence = double("base_confidence")
    val adjustedConfidence = double("adjusted_confidence")
    val hitRate = double("hit_rate")
    val sampleCount = integer("sample_count")
    val lastUpdatedAt = timestamp("last_updated_at")

    override val primaryKey = PrimaryKey(signalType)
}
