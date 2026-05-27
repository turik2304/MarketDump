package com.marketdump.storage

import com.marketdump.core.config.ApiKeys
import com.marketdump.storage.table.AiCallAuditsTable
import com.marketdump.storage.table.AnalysisResultsTable
import com.marketdump.storage.table.DecisionOutcomesTable
import com.marketdump.storage.table.DecisionsTable
import com.marketdump.storage.table.EmbeddingsTable
import com.marketdump.storage.table.FallbackStatesTable
import com.marketdump.storage.table.MarketEventsTable
import com.marketdump.storage.table.ModelPerformanceTable
import com.marketdump.storage.table.NonActionsTable
import com.marketdump.storage.table.SignalCalibrationsTable
import com.marketdump.storage.table.TelemetryEventsTable
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

private val logger = KotlinLogging.logger {}

internal class DatabaseFactory {

    private lateinit var dataSource: HikariDataSource

    fun init() {
        val config = HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://${ApiKeys.DB_HOST}:${ApiKeys.DB_PORT}/${ApiKeys.DB_NAME}"
            username = ApiKeys.DB_USER
            password = ApiKeys.DB_PASSWORD
            driverClassName = "org.postgresql.Driver"
            maximumPoolSize = 5
            isAutoCommit = false
            validate()
        }

        dataSource = HikariDataSource(config)
        Database.connect(dataSource)

        transaction {
            // Idempotent column widenings — SchemaUtils.createMissingTablesAndColumns adds
            // missing columns but does not ALTER existing ones. IF EXISTS keeps this safe
            // on fresh boots (SchemaUtils then creates the table at the new size directly).
            exec("ALTER TABLE IF EXISTS market_events ALTER COLUMN id TYPE VARCHAR(128)")

            SchemaUtils.createMissingTablesAndColumns(
                MarketEventsTable,
                AnalysisResultsTable,
                DecisionsTable,
                DecisionOutcomesTable,
                EmbeddingsTable,
                ModelPerformanceTable,
                SignalCalibrationsTable,
                NonActionsTable,
                AiCallAuditsTable,
                FallbackStatesTable,
                TelemetryEventsTable,
            )
        }

        logger.info { "Database initialized — tables created" }
    }

    fun close() {
        if (::dataSource.isInitialized) {
            dataSource.close()
            logger.info { "Database connection pool closed" }
        }
    }
}
