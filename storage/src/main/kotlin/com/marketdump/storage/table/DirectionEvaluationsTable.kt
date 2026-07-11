package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.json.jsonb

/**
 * v2 source-neutral direction-evaluation journal — one row per (cycle, symbol, source, lane).
 * Written every cycle for BOTH the trading source and the dark trend evaluation; the offline
 * Gate-B sweep and future replay fixtures read this instead of committee-conditioned
 * `analysis_results`.
 */
internal object DirectionEvaluationsTable : Table("direction_evaluations") {
    val id = varchar("id", 64)
    val cycleId = varchar("cycle_id", 64).nullable()
    val symbol = varchar("symbol", 32)
    val evaluatedAt = timestamp("evaluated_at")
    val directionSource = varchar("direction_source", 16)
    val executionMode = varchar("execution_mode", 16)
    val resolvedDirection = varchar("resolved_direction", 16).nullable()
    val consideredDirection = varchar("considered_direction", 16).nullable()
    val score = double("score").nullable()
    val signalPrice = double("signal_price").nullable()
    val signalPriceObservedAt = timestamp("signal_price_observed_at").nullable()
    val variant = varchar("variant", 40).nullable()
    val reason = text("reason").nullable()
    val evidence = jsonb("evidence", { it }, { it })
    val featureAsOf = timestamp("feature_as_of").nullable()
    val dark = bool("dark")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, evaluatedAt)
        index(false, symbol, evaluatedAt)
        index(false, cycleId)
        // The Gate-B sweep's access path: all DARK TREND rows for one symbol in time order.
        index(false, symbol, directionSource, dark, evaluatedAt)
    }
}
