package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

/**
 * Durable store for active fallback states (Phase 3b-ops).
 *
 * `trigger` is the PK because there is at most one active state per
 * [com.marketdump.core.model.FallbackTrigger]. `expiresAt` null means
 * manual deactivation is required.
 */
internal object FallbackStatesTable : Table("fallback_states") {
    val trigger = varchar("trigger", 48)
    val mode = varchar("mode", 32)
    val activatedAt = timestamp("activated_at")
    val expiresAt = timestamp("expires_at").nullable()
    val description = text("description")

    override val primaryKey = PrimaryKey(trigger)
}
