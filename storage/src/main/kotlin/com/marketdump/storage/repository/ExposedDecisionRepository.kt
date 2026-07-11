package com.marketdump.storage.repository

import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.model.TradingDecision
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.DecisionOutcomesTable
import com.marketdump.storage.table.DecisionsTable
import kotlin.time.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.core.*

private val json = Json { ignoreUnknownKeys = true }

// C.P1: position-OPEN decision types — a CloseLong/CloseShort never bounds closed-pnl attribution.
private val OPEN_DECISION_TYPES = listOf("OPEN_LONG", "OPEN_SHORT")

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
                // v2: reversal closes carry provenance too — the indexed column must match the
                // payload so exact joins to direction_evaluations work without payload parsing.
                is TradingDecision.CloseLong -> decision.sourceCycleId
                is TradingDecision.CloseShort -> decision.sourceCycleId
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

    override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = dbQuery {
        // C.P1 / Task #75: exclusive upper bound for closed-pnl attribution = the next REALIZED same-symbol open
        // (open OR outcome-proven). Two indexed lookups, take the earlier — equivalent to "is_open OR EXISTS
        // outcome", clearer than a correlated subquery. A phantom no-fill OPEN_* (closed, no outcome) is in
        // NEITHER set, so it never bounds. (symbol,timestamp) is indexed; decision_outcomes.decision_id is its PK.
        // The two reads aren't in one snapshot, but the only writer (the reconciler) holds cycleMutex, so a
        // same-symbol outcome can't land between them within a cycle — the accepted isolation gap (ADR P3.1).
        val openMin = DecisionsTable.selectAll()
            .where {
                (DecisionsTable.symbol eq symbol) and
                    (DecisionsTable.timestamp greater after) and
                    (DecisionsTable.decisionType inList OPEN_DECISION_TYPES) and
                    (DecisionsTable.isOpen eq true)
            }
            .orderBy(DecisionsTable.timestamp, SortOrder.ASC)
            .limit(1)
            .map { it[DecisionsTable.timestamp] }
            .firstOrNull()
        val outcomeProvenMin = DecisionsTable
            .join(
                DecisionOutcomesTable,
                JoinType.INNER,
                onColumn = DecisionsTable.id,
                otherColumn = DecisionOutcomesTable.decisionId,
            )
            .selectAll()
            .where {
                (DecisionsTable.symbol eq symbol) and
                    (DecisionsTable.timestamp greater after) and
                    (DecisionsTable.decisionType inList OPEN_DECISION_TYPES)
            }
            .orderBy(DecisionsTable.timestamp, SortOrder.ASC)
            .limit(1)
            .map { it[DecisionsTable.timestamp] }
            .firstOrNull()
        listOfNotNull(openMin, outcomeProvenMin).minOrNull()
    }
}

private fun TradingDecision.decisionType(): String = when (this) {
    is TradingDecision.OpenLong -> "OPEN_LONG"
    is TradingDecision.OpenShort -> "OPEN_SHORT"
    is TradingDecision.CloseLong -> "CLOSE_LONG"
    is TradingDecision.CloseShort -> "CLOSE_SHORT"
    is TradingDecision.Hold -> "HOLD"
}
