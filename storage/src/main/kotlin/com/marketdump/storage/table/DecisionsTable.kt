package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.json.jsonb
import org.jetbrains.exposed.v1.datetime.timestamp

internal object DecisionsTable : Table("decisions") {
    val id = varchar("id", 64)
    val decisionType = varchar("decision_type", 32)
    val symbol = varchar("symbol", 32)
    val timestamp = timestamp("timestamp")
    val tradingMode = varchar("trading_mode", 16)
    val autonomyPhase = varchar("autonomy_phase", 32)
    val isOpen = bool("is_open")
    val originalDecisionId = varchar("original_decision_id", 64).nullable()
    val sourceCycleId = varchar("source_cycle_id", 64).nullable()
    val payload = jsonb("payload", { it }, { it })

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, timestamp)
        index(false, symbol, timestamp)
        index(false, isOpen)
        index(false, originalDecisionId)
        index(false, sourceCycleId)
    }
}
