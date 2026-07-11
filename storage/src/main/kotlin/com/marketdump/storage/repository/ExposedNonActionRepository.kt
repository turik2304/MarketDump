package com.marketdump.storage.repository

import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.SignalDirection
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.NonActionsTable
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

internal class ExposedNonActionRepository : NonActionRepository {

    override suspend fun save(record: NonActionRecord) = dbQuery {
        NonActionsTable.insert {
            it[id] = record.id
            it[timestamp] = record.timestamp
            it[symbol] = record.symbol
            it[consideredDirection] = record.consideredDirection.name
            it[rejectionReason] = record.rejectionReason
            it[signalConfidence] = record.signalConfidence
            it[hypotheticalEntryPrice] = record.hypotheticalEntryPrice
            it[hypotheticalOutcomePercent] = record.hypotheticalOutcomePercent
            it[reviewedAt] = record.reviewedAt
            it[cycleId] = record.cycleId
            it[directionSource] = record.directionSource?.name
            it[executionMode] = record.executionMode?.name
            it[directionStrength] = record.directionStrength
        }
        Unit
    }

    override suspend fun findRecent(limit: Int): List<NonActionRecord> = dbQuery {
        NonActionsTable.selectAll()
            .orderBy(NonActionsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { it.toRecord() }
    }

    override suspend fun findUnscored(maturedBefore: Instant, notOlderThan: Instant, limit: Int): List<NonActionRecord> = dbQuery {
        NonActionsTable.selectAll()
            .where {
                NonActionsTable.reviewedAt.isNull() and
                    (NonActionsTable.timestamp less maturedBefore) and
                    (NonActionsTable.timestamp greaterEq notOlderThan)
            }
            .orderBy(NonActionsTable.timestamp, SortOrder.ASC)
            .limit(limit)
            .map { it.toRecord() }
    }

    override suspend fun updateOutcome(id: String, hypotheticalOutcomePercent: Double, reviewedAt: Instant) = dbQuery {
        NonActionsTable.update({ NonActionsTable.id eq id }) {
            it[NonActionsTable.hypotheticalOutcomePercent] = hypotheticalOutcomePercent
            it[NonActionsTable.reviewedAt] = reviewedAt
        }
        Unit
    }

    override suspend fun markReviewed(id: String, reviewedAt: Instant) = dbQuery {
        NonActionsTable.update({ NonActionsTable.id eq id }) {
            it[NonActionsTable.reviewedAt] = reviewedAt
        }
        Unit
    }

    private fun ResultRow.toRecord() = NonActionRecord(
        id = this[NonActionsTable.id],
        timestamp = this[NonActionsTable.timestamp],
        symbol = this[NonActionsTable.symbol],
        consideredDirection = SignalDirection.valueOf(this[NonActionsTable.consideredDirection]),
        rejectionReason = this[NonActionsTable.rejectionReason],
        signalConfidence = this[NonActionsTable.signalConfidence],
        hypotheticalEntryPrice = this[NonActionsTable.hypotheticalEntryPrice],
        hypotheticalOutcomePercent = this[NonActionsTable.hypotheticalOutcomePercent],
        reviewedAt = this[NonActionsTable.reviewedAt],
        cycleId = this[NonActionsTable.cycleId],
        directionSource = this[NonActionsTable.directionSource]?.let { DirectionSourceKind.valueOf(it) },
        executionMode = this[NonActionsTable.executionMode]?.let { ExecutionMode.valueOf(it) },
        directionStrength = this[NonActionsTable.directionStrength],
    )
}
