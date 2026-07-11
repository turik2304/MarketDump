package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

internal object NonActionsTable : Table("non_actions") {
    val id = varchar("id", 64)
    val timestamp = timestamp("timestamp")
    val symbol = varchar("symbol", 32)
    val consideredDirection = varchar("considered_direction", 16)
    val rejectionReason = text("rejection_reason")
    // Nullable since v2 (trend-sourced rejections carry no confidence). Existing deployments
    // need the one-time DROP NOT NULL migration in DatabaseFactory — createMissingTablesAndColumns
    // does not relax nullability on existing columns.
    val signalConfidence = double("signal_confidence").nullable()
    val hypotheticalEntryPrice = double("hypothetical_entry_price")
    val hypotheticalOutcomePercent = double("hypothetical_outcome_percent").nullable()
    val reviewedAt = timestamp("reviewed_at").nullable()

    // v2 (all nullable — added by createMissingTablesAndColumns on existing deployments;
    // null on historical rows means COMMITTEE/MARKET by contract).
    val cycleId = varchar("cycle_id", 64).nullable()
    val directionSource = varchar("direction_source", 16).nullable()
    val executionMode = varchar("execution_mode", 16).nullable()
    val directionStrength = double("direction_strength").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, NonActionsTable.timestamp)
    }
}
