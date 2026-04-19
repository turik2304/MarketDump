package com.marketdump.storage.repository

import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.model.TradingDecision
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.DecisionsTable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.core.*

private val json = Json { ignoreUnknownKeys = true }

internal class ExposedDecisionRepository : DecisionRepository {

    override suspend fun save(decision: TradingDecision) = dbQuery {
        DecisionsTable.insertIgnore {
            it[id] = decision.id
            it[decisionType] = decision.decisionType()
            it[symbol] = decision.symbol
            it[timestamp] = decision.timestamp
            it[tradingMode] = decision.tradingMode.name
            it[autonomyPhase] = decision.autonomyPhase.name
            it[isOpen] = when (decision) {
                is TradingDecision.OpenLong, is TradingDecision.OpenShort -> true
                is TradingDecision.CloseLong, is TradingDecision.CloseShort, is TradingDecision.Hold -> false
            }
            it[originalDecisionId] = when (decision) {
                is TradingDecision.CloseLong -> decision.originalDecisionId.takeIf { s -> s.isNotBlank() }
                is TradingDecision.CloseShort -> decision.originalDecisionId.takeIf { s -> s.isNotBlank() }
                else -> null
            }
            it[sourceCycleId] = when (decision) {
                is TradingDecision.OpenLong -> decision.sourceCycleId
                is TradingDecision.OpenShort -> decision.sourceCycleId
                else -> null
            }
            it[payload] = json.encodeToString(decision)
        }
        Unit
    }

    override suspend fun findById(id: String): TradingDecision? = dbQuery {
        DecisionsTable.selectAll()
            .where { DecisionsTable.id eq id }
            .map { json.decodeFromString<TradingDecision>(it[DecisionsTable.payload]) }
            .singleOrNull()
    }

    override suspend fun findOpen(limit: Int): List<TradingDecision> = dbQuery {
        DecisionsTable.selectAll()
            .where { DecisionsTable.isOpen eq true }
            .orderBy(DecisionsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { json.decodeFromString<TradingDecision>(it[DecisionsTable.payload]) }
    }

    override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = dbQuery {
        DecisionsTable.selectAll()
            .where { (DecisionsTable.isOpen eq true) and (DecisionsTable.symbol eq symbol) }
            .orderBy(DecisionsTable.timestamp, SortOrder.DESC)
            .limit(1)
            .map { json.decodeFromString<TradingDecision>(it[DecisionsTable.payload]) }
            .singleOrNull()
    }

    override suspend fun markClosed(decisionId: String): Unit = dbQuery {
        DecisionsTable.update({ DecisionsTable.id eq decisionId }) {
            it[isOpen] = false
        }
        Unit
    }

    override suspend fun findLatestCloseForOriginalDecision(
        originalDecisionId: String,
    ): TradingDecision? = dbQuery {
        DecisionsTable.selectAll()
            .where { DecisionsTable.originalDecisionId eq originalDecisionId }
            .orderBy(DecisionsTable.timestamp, SortOrder.DESC)
            .limit(1)
            .map { json.decodeFromString<TradingDecision>(it[DecisionsTable.payload]) }
            .singleOrNull()
    }
}

private fun TradingDecision.decisionType(): String = when (this) {
    is TradingDecision.OpenLong -> "OPEN_LONG"
    is TradingDecision.OpenShort -> "OPEN_SHORT"
    is TradingDecision.CloseLong -> "CLOSE_LONG"
    is TradingDecision.CloseShort -> "CLOSE_SHORT"
    is TradingDecision.Hold -> "HOLD"
}
