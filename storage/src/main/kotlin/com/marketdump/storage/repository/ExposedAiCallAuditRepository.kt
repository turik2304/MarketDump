package com.marketdump.storage.repository

import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.model.AiCallStatus
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.AiCallAuditsTable
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

internal class ExposedAiCallAuditRepository : AiCallAuditRepository {

    override suspend fun save(audit: AiCallAudit) = dbQuery {
        AiCallAuditsTable.insertIgnore {
            it[id] = audit.id
            it[cycleId] = audit.cycleId
            it[provider] = audit.provider
            it[modelId] = audit.modelId
            it[symbol] = audit.symbol
            it[promptHash] = audit.promptHash
            it[promptExcerpt] = audit.promptExcerpt
            it[responseExcerpt] = audit.responseExcerpt
            it[payload] = audit.payload
            it[inputTokens] = audit.inputTokens
            it[outputTokens] = audit.outputTokens
            it[thinkingTokens] = audit.thinkingTokens
            it[costUsd] = audit.costUsd
            it[latencyMs] = audit.latencyMs
            it[status] = audit.status.name
            it[errorMessage] = audit.errorMessage
            it[timestamp] = audit.timestamp
        }
        Unit
    }

    override suspend fun totalCostSince(since: Instant): Double = dbQuery {
        val sumCol = AiCallAuditsTable.costUsd.sum()
        AiCallAuditsTable
            .select(sumCol)
            .where { (AiCallAuditsTable.timestamp greaterEq since) and (AiCallAuditsTable.costUsd greater 0.0) }
            .firstOrNull()
            ?.get(sumCol)
            ?: 0.0
    }

    override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = dbQuery {
        val query = AiCallAuditsTable.selectAll()
        if (provider != null) {
            query.where { AiCallAuditsTable.provider eq provider }
        }
        query.orderBy(AiCallAuditsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { it.toAudit() }
    }

    private fun ResultRow.toAudit(): AiCallAudit = AiCallAudit(
        id = this[AiCallAuditsTable.id],
        cycleId = this[AiCallAuditsTable.cycleId],
        provider = this[AiCallAuditsTable.provider],
        modelId = this[AiCallAuditsTable.modelId],
        symbol = this[AiCallAuditsTable.symbol],
        promptHash = this[AiCallAuditsTable.promptHash],
        promptExcerpt = this[AiCallAuditsTable.promptExcerpt],
        responseExcerpt = this[AiCallAuditsTable.responseExcerpt],
        payload = this[AiCallAuditsTable.payload],
        inputTokens = this[AiCallAuditsTable.inputTokens],
        outputTokens = this[AiCallAuditsTable.outputTokens],
        thinkingTokens = this[AiCallAuditsTable.thinkingTokens],
        costUsd = this[AiCallAuditsTable.costUsd],
        latencyMs = this[AiCallAuditsTable.latencyMs],
        status = AiCallStatus.valueOf(this[AiCallAuditsTable.status]),
        errorMessage = this[AiCallAuditsTable.errorMessage],
        timestamp = this[AiCallAuditsTable.timestamp],
    )
}
