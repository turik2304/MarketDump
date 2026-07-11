package com.marketdump.storage

import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.SignalDirection
import com.marketdump.storage.DatabaseFactory.Companion.runSchemaMigrations
import com.marketdump.storage.repository.ExposedNonActionRepository
import com.marketdump.storage.table.NonActionsTable
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * v2 upgrade test AGAINST AN EXISTING (v1-shaped) DATABASE, not just a fresh schema
 * (Codex plan-review finding #9): pre-creates the legacy `non_actions` table exactly as v1
 * deployments have it (NOT NULL signal_confidence, no v2 columns), runs the SAME
 * [DatabaseFactory.runSchemaMigrations] sequence production boots with, then proves:
 *  - the legacy row reads back unchanged, with null v2 stamps (= COMMITTEE/MARKET by contract);
 *  - a v2 trend-sourced row (null confidence + stamps + directionStrength) round-trips.
 *
 * Scope: NonActionsTable only — the one table whose EXISTING shape changes. The jsonb-typed
 * tables (incl. the new direction_evaluations journal) cannot be created on H2 and are
 * exercised by the production PG boot path instead. Follow-up (before Gate B relies on the
 * journal): a Testcontainers-PostgreSQL round-trip test for ExposedDirectionEvaluationRepository.
 */
class SchemaUpgradeTest {

    @Test
    fun `v1 non_actions upgrades in place — legacy rows survive, v2 rows accepted`() = runTest {
        Database.connect(
            "jdbc:h2:mem:upgrade_${System.nanoTime()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver",
        )

        // 1) The EXISTING v1 schema + one legacy row, exactly as a deployed database has them.
        transaction {
            exec(
                """
                CREATE TABLE non_actions (
                    id VARCHAR(64) PRIMARY KEY,
                    "timestamp" TIMESTAMP NOT NULL,
                    symbol VARCHAR(32) NOT NULL,
                    considered_direction VARCHAR(16) NOT NULL,
                    rejection_reason TEXT NOT NULL,
                    signal_confidence DOUBLE PRECISION NOT NULL,
                    hypothetical_entry_price DOUBLE PRECISION NOT NULL,
                    hypothetical_outcome_percent DOUBLE PRECISION NULL,
                    reviewed_at TIMESTAMP NULL
                )
                """.trimIndent(),
            )
            exec(
                """
                INSERT INTO non_actions
                    (id, "timestamp", symbol, considered_direction, rejection_reason,
                     signal_confidence, hypothetical_entry_price)
                VALUES
                    ('legacy-1', TIMESTAMP '2026-06-01 12:00:00', 'BTCUSDT', 'LONG',
                     'Average confidence 0.55 below minimum 0.6', 0.55, 63000.0)
                """.trimIndent(),
            )
        }

        // 2) The production migration sequence (scoped to the table under upgrade).
        transaction {
            runSchemaMigrations(tables = listOf(NonActionsTable))
        }

        val repo = ExposedNonActionRepository()

        // 3) A v2 trend-sourced rejection: NULL confidence, stamped source/mode/strength/cycle.
        repo.save(
            NonActionRecord(
                id = "v2-trend-1",
                timestamp = Instant.parse("2026-07-10T10:00:00Z"),
                symbol = "BTCUSDT",
                consideredDirection = SignalDirection.SHORT,
                rejectionReason = "below_slope_floor",
                signalConfidence = null,
                hypotheticalEntryPrice = 62000.0,
                cycleId = "cycle-42",
                directionSource = DirectionSourceKind.TREND,
                executionMode = ExecutionMode.MARKET,
                directionStrength = 0.042,
            ),
        )

        val rows = repo.findRecent(limit = 10).associateBy { it.id }
        assertEquals(2, rows.size, "both the legacy and the v2 row must be readable")

        val legacy = rows.getValue("legacy-1")
        assertEquals(0.55, legacy.signalConfidence)
        assertEquals(63000.0, legacy.hypotheticalEntryPrice)
        // Backward-compat contract: absent stamps read as null == COMMITTEE/MARKET semantics.
        assertNull(legacy.cycleId)
        assertNull(legacy.directionSource)
        assertNull(legacy.executionMode)
        assertNull(legacy.directionStrength)

        val v2 = rows.getValue("v2-trend-1")
        assertNull(v2.signalConfidence, "trend rows must persist a NULL confidence, not a fake one")
        assertEquals(DirectionSourceKind.TREND, v2.directionSource)
        assertEquals(ExecutionMode.MARKET, v2.executionMode)
        assertEquals(0.042, v2.directionStrength)
        assertEquals("cycle-42", v2.cycleId)
        assertTrue(v2.rejectionReason == "below_slope_floor")
    }
}
