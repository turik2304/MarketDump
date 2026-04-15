package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.json.jsonb
import org.jetbrains.exposed.v1.datetime.timestamp

internal object DecisionOutcomesTable : Table("decision_outcomes") {
    val decisionId = varchar("decision_id", 64)
    val tradingMode = varchar("trading_mode", 16)
    val exitReason = varchar("exit_reason", 32)
    val pnlPercent = double("pnl_percent")
    val durationSeconds = long("duration_seconds")
    val currentRegime = varchar("current_regime", 32)
    val createdAt = timestamp("created_at")
    val closedAt = timestamp("closed_at")
    val portfolioEquityAtClose = double("portfolio_equity_at_close")
    val payload = jsonb("payload", { it }, { it })

    override val primaryKey = PrimaryKey(decisionId)

    init {
        index(false, closedAt)
    }
}
