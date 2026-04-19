package com.marketdump.storage.repository

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.TradingMode
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.DecisionOutcomesTable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll

private val json = Json { ignoreUnknownKeys = true }

internal class ExposedDecisionOutcomeRepository : DecisionOutcomeRepository {

    override suspend fun save(outcome: DecisionOutcome) = dbQuery {
        DecisionOutcomesTable.insertIgnore {
            it[decisionId] = outcome.decisionId
            it[tradingMode] = outcome.tradingMode.name
            it[exitReason] = outcome.exitReason.name
            it[pnlPercent] = outcome.pnlPercent
            it[durationSeconds] = outcome.duration.inWholeSeconds
            it[currentRegime] = outcome.currentRegime.name
            it[createdAt] = Clock.System.now()
            it[closedAt] = outcome.closedAt
            it[portfolioEquityAtClose] = outcome.portfolioEquityAtClose
            it[payload] = json.encodeToString(outcome)
        }
        Unit
    }

    override suspend fun findByDecisionId(decisionId: String): DecisionOutcome? = dbQuery {
        DecisionOutcomesTable.selectAll()
            .where { DecisionOutcomesTable.decisionId eq decisionId }
            .map { json.decodeFromString<DecisionOutcome>(it[DecisionOutcomesTable.payload]) }
            .singleOrNull()
    }

    override suspend fun findSince(since: Instant): List<DecisionOutcome> = dbQuery {
        DecisionOutcomesTable.selectAll()
            .where { DecisionOutcomesTable.closedAt greaterEq since }
            .orderBy(DecisionOutcomesTable.closedAt, SortOrder.DESC)
            .map { json.decodeFromString<DecisionOutcome>(it[DecisionOutcomesTable.payload]) }
    }

    override suspend fun findEligibleForCalibration(
        windowStart: Instant,
        windowEnd: Instant,
        cutoff: Instant?,
    ): List<DecisionOutcome> = dbQuery {
        val effectiveStart = if (cutoff != null && cutoff > windowStart) cutoff else windowStart
        val eligibleModes = listOf(TradingMode.PAPER.name, TradingMode.LIVE.name)
        DecisionOutcomesTable.selectAll()
            .where {
                (DecisionOutcomesTable.closedAt greaterEq effectiveStart) and
                    (DecisionOutcomesTable.closedAt less windowEnd) and
                    (DecisionOutcomesTable.tradingMode inList eligibleModes)
            }
            .orderBy(DecisionOutcomesTable.closedAt, SortOrder.ASC)
            .map { json.decodeFromString<DecisionOutcome>(it[DecisionOutcomesTable.payload]) }
    }
}
