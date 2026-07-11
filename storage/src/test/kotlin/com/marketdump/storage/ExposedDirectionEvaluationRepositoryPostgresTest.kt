package com.marketdump.storage

import com.marketdump.core.model.DirectionEvaluationRecord
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.storage.DatabaseFactory.Companion.runSchemaMigrations
import com.marketdump.storage.repository.ExposedDirectionEvaluationRepository
import com.marketdump.storage.table.DirectionEvaluationsTable
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import kotlin.time.Instant

/**
 * REAL-PostgreSQL round-trip for the Gate-B journal (closes the SchemaUpgradeTest follow-up): H2
 * cannot create the jsonb-typed `direction_evaluations` table, so before Gate B trusts the fixture
 * export this test must have ONE green run in a Docker-capable environment (`:storage:postgresTest`).
 *
 * @Tag("docker"): excluded from the normal `test` task (Docker-less machines stay green); the
 * dedicated task includes it and assumption-skips when no Docker daemon is reachable.
 */
@Tag("docker")
class ExposedDirectionEvaluationRepositoryPostgresTest {

    @Test
    fun `jsonb evidence, enums, nullable directions and timestamps round-trip on real PostgreSQL`() = runTest {
        assumeTrue(
            runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false),
            "Docker daemon unavailable — skipping the PostgreSQL round-trip (run :storage:postgresTest where Docker exists)",
        )
        PostgreSQLContainer("postgres:17-alpine").use { pg ->
            pg.start()
            Database.connect(pg.jdbcUrl, driver = "org.postgresql.Driver", user = pg.username, password = pg.password)
            transaction { runSchemaMigrations(listOf(DirectionEvaluationsTable)) }

            val repo = ExposedDirectionEvaluationRepository()
            val dark = DirectionEvaluationRecord(
                id = "ev-dark-1",
                cycleId = "cyc-1",
                symbol = "BTCUSDT",
                evaluatedAt = Instant.fromEpochMilliseconds(1_783_938_168_000),
                directionSource = DirectionSourceKind.TREND,
                executionMode = ExecutionMode.MARKET,
                resolvedDirection = SignalDirection.LONG,
                score = 0.237841306132755,
                signalPrice = 64137.3,
                signalPriceObservedAt = Instant.fromEpochMilliseconds(1_783_938_168_000),
                variant = TrendVariant.FOUR_HOUR,
                evidence = mapOf("slope4hPct" to 0.237841306132755, "slopeFloorPct" to 0.0),
                featureAsOf = Instant.fromEpochMilliseconds(1_783_938_168_000),
                dark = true,
            )
            val committee = DirectionEvaluationRecord(
                id = "ev-cmt-1",
                cycleId = "cyc-1",
                symbol = "BTCUSDT",
                evaluatedAt = Instant.fromEpochMilliseconds(1_783_938_203_000),
                directionSource = DirectionSourceKind.COMMITTEE,
                executionMode = ExecutionMode.MARKET,
                resolvedDirection = null,
                score = 0.60333,
                signalPrice = 64137.3,
                signalPriceObservedAt = null,
                variant = null,
                reason = "Consensus 33% below minimum 67%",
                evidence = emptyMap(),
                featureAsOf = null,
                dark = false,
            )
            repo.save(dark)
            repo.save(committee)

            val loaded = repo.findRecent(limit = 10).associateBy { it.id }
            assertEquals(2, loaded.size)
            val d = loaded.getValue("ev-dark-1")
            assertEquals(DirectionSourceKind.TREND, d.directionSource)
            assertEquals(SignalDirection.LONG, d.resolvedDirection)
            assertEquals(TrendVariant.FOUR_HOUR, d.variant)
            assertEquals(0.237841306132755, d.evidence["slope4hPct"])
            assertEquals(Instant.fromEpochMilliseconds(1_783_938_168_000), d.featureAsOf)
            assertTrue(d.dark)
            val c = loaded.getValue("ev-cmt-1")
            assertNull(c.resolvedDirection)
            assertNull(c.featureAsOf)
            assertNull(c.variant)
            assertTrue(c.evidence.isEmpty())
            assertEquals("Consensus 33% below minimum 67%", c.reason)
            assertTrue(!c.dark)
        }
    }
}
