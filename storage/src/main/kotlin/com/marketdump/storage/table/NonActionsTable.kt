package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

internal object NonActionsTable : Table("non_actions") {
    val id = varchar("id", 64)
    val timestamp = timestamp("timestamp")
    val symbol = varchar("symbol", 32)
    val consideredDirection = varchar("considered_direction", 16)
    val rejectionReason = text("rejection_reason")
    val signalConfidence = double("signal_confidence")
    val hypotheticalEntryPrice = double("hypothetical_entry_price")
    val hypotheticalOutcomePercent = double("hypothetical_outcome_percent").nullable()
    val reviewedAt = timestamp("reviewed_at").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, NonActionsTable.timestamp)
    }
}
