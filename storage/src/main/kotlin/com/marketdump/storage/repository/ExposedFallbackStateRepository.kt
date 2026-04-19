package com.marketdump.storage.repository

import com.marketdump.core.api.FallbackStateRepository
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.FallbackStatesTable
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

internal class ExposedFallbackStateRepository : FallbackStateRepository {

    override suspend fun upsert(state: FallbackState) = dbQuery {
        val triggerName = state.trigger?.name
            ?: error("FallbackState without trigger cannot be persisted: $state")
        FallbackStatesTable.upsert(FallbackStatesTable.trigger) {
            it[trigger] = triggerName
            it[mode] = state.mode.name
            it[activatedAt] = state.activatedAt
                ?: error("FallbackState.activatedAt must be non-null for persistence")
            it[expiresAt] = state.expiresAt
            it[description] = state.description
        }
        Unit
    }

    override suspend fun delete(trigger: FallbackTrigger) = dbQuery {
        FallbackStatesTable.deleteWhere { FallbackStatesTable.trigger eq trigger.name }
        Unit
    }

    override suspend fun findAllActive(now: Instant): List<FallbackState> = dbQuery {
        FallbackStatesTable.selectAll()
            .where {
                (FallbackStatesTable.expiresAt.isNull()) or
                    (FallbackStatesTable.expiresAt greater now)
            }
            .orderBy(FallbackStatesTable.activatedAt, SortOrder.ASC)
            .mapNotNull { it.toFallbackState() }
    }

    override suspend fun deleteExpired(now: Instant): Int = dbQuery {
        FallbackStatesTable.deleteWhere {
            (expiresAt.isNotNull()) and (expiresAt lessEq now)
        }
    }

    private fun ResultRow.toFallbackState(): FallbackState? {
        val triggerName = this[FallbackStatesTable.trigger]
        val trigger = runCatching { FallbackTrigger.valueOf(triggerName) }.getOrNull()
            ?: return null
        val modeName = this[FallbackStatesTable.mode]
        val mode = runCatching { FallbackMode.valueOf(modeName) }.getOrNull()
            ?: return null
        return FallbackState(
            mode = mode,
            trigger = trigger,
            activatedAt = this[FallbackStatesTable.activatedAt],
            expiresAt = this[FallbackStatesTable.expiresAt],
            description = this[FallbackStatesTable.description],
        )
    }
}
