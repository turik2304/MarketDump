package com.marketdump.storage.repository

import com.marketdump.core.api.SignalCalibrationEntry
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.SignalCalibrationsTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import org.jetbrains.exposed.v1.core.*

internal class ExposedSignalCalibrationRepository : SignalCalibrationRepository {

    override suspend fun save(entry: SignalCalibrationEntry) = dbQuery {
        SignalCalibrationsTable.upsert {
            it[signalType] = entry.signalType
            it[baseConfidence] = entry.baseConfidence
            it[adjustedConfidence] = entry.adjustedConfidence
            it[hitRate] = entry.hitRate
            it[sampleCount] = entry.sampleCount
            it[lastUpdatedAt] = entry.lastUpdatedAt
        }
        Unit
    }

    override suspend fun findBySignalType(signalType: String): SignalCalibrationEntry? = dbQuery {
        SignalCalibrationsTable.selectAll()
            .where { SignalCalibrationsTable.signalType eq signalType }
            .map { it.toEntry() }
            .singleOrNull()
    }

    override suspend fun findAll(): List<SignalCalibrationEntry> = dbQuery {
        SignalCalibrationsTable.selectAll()
            .map { it.toEntry() }
    }

    private fun ResultRow.toEntry() = SignalCalibrationEntry(
        signalType = this[SignalCalibrationsTable.signalType],
        baseConfidence = this[SignalCalibrationsTable.baseConfidence],
        adjustedConfidence = this[SignalCalibrationsTable.adjustedConfidence],
        hitRate = this[SignalCalibrationsTable.hitRate],
        sampleCount = this[SignalCalibrationsTable.sampleCount],
        lastUpdatedAt = this[SignalCalibrationsTable.lastUpdatedAt],
    )
}
