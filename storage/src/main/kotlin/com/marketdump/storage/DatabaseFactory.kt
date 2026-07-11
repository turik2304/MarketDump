package com.marketdump.storage

import com.marketdump.core.config.ApiKeys
import com.marketdump.storage.table.AiCallAuditsTable
import com.marketdump.storage.table.AnalysisResultsTable
import com.marketdump.storage.table.DecisionOutcomesTable
import com.marketdump.storage.table.DecisionsTable
import com.marketdump.storage.table.DirectionEvaluationsTable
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
            runSchemaMigrations()
        }

        logger.info { "Database initialized — tables created" }
    }

    fun close() {
        if (::dataSource.isInitialized) {
            dataSource.close()
            logger.info { "Database connection pool closed" }
        }
    }

    companion object {

        /** Every persisted table, in creation order. The default migration scope. */
        internal val ALL_TABLES = listOf(
            MarketEventsTable,
            AnalysisResultsTable,
            DecisionsTable,
            DecisionOutcomesTable,
            DirectionEvaluationsTable,
            EmbeddingsTable,
            ModelPerformanceTable,
            SignalCalibrationsTable,
            NonActionsTable,
            AiCallAuditsTable,
            FallbackStatesTable,
            TelemetryEventsTable,
        )

        /**
         * The ONE schema-migration sequence — shared by production boot and the schema-upgrade
         * test so what is tested IS what runs. [tables] narrows the scope for tests only
         * (H2 cannot create the jsonb-typed tables); production always migrates [ALL_TABLES].
         *
         * Raw ALTERs first: SchemaUtils.createMissingTablesAndColumns adds missing columns but
         * never ALTERs existing ones (type widening, nullability). IF EXISTS keeps each safe on
         * fresh boots, where SchemaUtils then creates the table in its final shape directly.
         */
        internal fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.runSchemaMigrations(
            tables: List<org.jetbrains.exposed.v1.core.Table> = ALL_TABLES,
        ) {
            exec("ALTER TABLE IF EXISTS market_events ALTER COLUMN id TYPE VARCHAR(128)")
            // v2: signal_confidence became nullable (trend-sourced rejections carry no AI
            // confidence — slope strength is journaled separately, never disguised as one).
            exec("ALTER TABLE IF EXISTS non_actions ALTER COLUMN signal_confidence DROP NOT NULL")

            SchemaUtils.createMissingTablesAndColumns(*tables.toTypedArray())
        }
    }
}
