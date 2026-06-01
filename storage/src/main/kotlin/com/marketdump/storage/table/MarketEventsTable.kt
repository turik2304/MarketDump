package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.json.jsonb
import org.jetbrains.exposed.v1.datetime.timestamp

internal object MarketEventsTable : Table("market_events") {
    val id = varchar("id", 128)
    val eventType = varchar("event_type", 32)
    val dataSource = varchar("source", 32)
    val symbol = varchar("symbol", 32).nullable()
    val symbols = text("symbols").nullable() // stored as comma-separated for array-like queries
    val timestamp = timestamp("timestamp")
    val payload = jsonb("payload", { it }, { it })

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, timestamp)
        index(false, symbol, timestamp)
        index(false, eventType)
        // Curated per-type lookups (findRecentByType): symbol + event_type, newest-first.
        // Auto-applied by SchemaUtils.createMissingTablesAndColumns (also backfills on the live DB).
        index(false, symbol, eventType, timestamp)
    }
}
