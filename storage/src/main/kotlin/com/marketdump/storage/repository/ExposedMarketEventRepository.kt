package com.marketdump.storage.repository

import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.MarketEventsTable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.core.*

private val json = Json { ignoreUnknownKeys = true }

internal class ExposedMarketEventRepository : MarketEventRepository {

    override suspend fun save(event: MarketEvent) = dbQuery {
        MarketEventsTable.insertIgnore {
            it[id] = event.id
            it[eventType] = event.eventType()
            it[dataSource] = event.source.name
            it[symbol] = event.singleSymbol()
            it[symbols] = event.symbolsList()
            it[timestamp] = event.timestamp
            it[payload] = json.encodeToString(event)
        }
        Unit
    }

    override suspend fun saveAll(events: List<MarketEvent>) = dbQuery {
        MarketEventsTable.batchInsert(events, ignore = true) { event ->
            this[MarketEventsTable.id] = event.id
            this[MarketEventsTable.eventType] = event.eventType()
            this[MarketEventsTable.dataSource] = event.source.name
            this[MarketEventsTable.symbol] = event.singleSymbol()
            this[MarketEventsTable.symbols] = event.symbolsList()
            this[MarketEventsTable.timestamp] = event.timestamp
            this[MarketEventsTable.payload] = json.encodeToString(event)
        }
        Unit
    }

    override suspend fun findRecent(symbol: String?, limit: Int): List<MarketEvent> = dbQuery {
        val query = MarketEventsTable.selectAll()
        if (symbol != null) {
            query.where {
                (MarketEventsTable.symbol eq symbol) or
                    (MarketEventsTable.symbols eq symbol) or
                    (MarketEventsTable.symbols like "$symbol,%") or
                    (MarketEventsTable.symbols like "%,$symbol,%") or
                    (MarketEventsTable.symbols like "%,$symbol")
            }
        }
        query.orderBy(MarketEventsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { json.decodeFromString<MarketEvent>(it[MarketEventsTable.payload]) }
    }

    override suspend fun findRecentByType(
        symbol: String,
        eventType: MarketEventType,
        limit: Int,
    ): List<MarketEvent> = dbQuery {
        MarketEventsTable.selectAll()
            .where {
                (MarketEventsTable.eventType eq eventType.wire) and
                    ((MarketEventsTable.symbol eq symbol) or
                        (MarketEventsTable.symbols eq symbol) or
                        (MarketEventsTable.symbols like "$symbol,%") or
                        (MarketEventsTable.symbols like "%,$symbol,%") or
                        (MarketEventsTable.symbols like "%,$symbol"))
            }
            .orderBy(MarketEventsTable.timestamp, SortOrder.DESC)
            .limit(limit)
            .map { json.decodeFromString<MarketEvent>(it[MarketEventsTable.payload]) }
    }

    override suspend fun findBetween(
        symbol: String,
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<MarketEvent> = dbQuery {
        MarketEventsTable.selectAll()
            .where {
                (MarketEventsTable.timestamp greaterEq from) and
                    (MarketEventsTable.timestamp lessEq to) and
                    ((MarketEventsTable.symbol eq symbol) or
                        (MarketEventsTable.symbols eq symbol) or
                        (MarketEventsTable.symbols like "$symbol,%") or
                        (MarketEventsTable.symbols like "%,$symbol,%") or
                        (MarketEventsTable.symbols like "%,$symbol"))
            }
            .orderBy(MarketEventsTable.timestamp, SortOrder.ASC)
            .limit(limit)
            .map { json.decodeFromString<MarketEvent>(it[MarketEventsTable.payload]) }
    }
}

private fun MarketEvent.eventType(): String = when (this) {
    is MarketEvent.PriceUpdate -> "PRICE_UPDATE"
    is MarketEvent.OnChainMetric -> "ON_CHAIN_METRIC"
    is MarketEvent.NewsSignal -> "NEWS_SIGNAL"
    is MarketEvent.SocialMetric -> "SOCIAL_METRIC"
    is MarketEvent.CandleUpdate -> "CANDLE_UPDATE"
    is MarketEvent.LiquidationEvent -> "LIQUIDATION_EVENT"
    is MarketEvent.DerivativeMetric -> "DERIVATIVE_METRIC"
}

private fun MarketEvent.singleSymbol(): String? = when (this) {
    is MarketEvent.PriceUpdate -> symbol
    is MarketEvent.OnChainMetric -> symbol
    is MarketEvent.NewsSignal -> null
    is MarketEvent.SocialMetric -> symbol
    is MarketEvent.CandleUpdate -> symbol
    is MarketEvent.LiquidationEvent -> symbol
    is MarketEvent.DerivativeMetric -> symbol
}

private fun MarketEvent.symbolsList(): String? = when (this) {
    is MarketEvent.NewsSignal -> if (symbols.isNotEmpty()) symbols.joinToString(",") else null
    else -> null
}
