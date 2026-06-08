package com.marketdump.strategy

import com.marketdump.core.api.FallbackStateRepository
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class FallbackStateRegistryPersistenceTest {

    private class FakeRepo : FallbackStateRepository {
        val rows = mutableMapOf<FallbackTrigger, FallbackState>()
        var deleteExpiredCalls = 0
        override suspend fun upsert(state: FallbackState) {
            val trigger = state.trigger ?: error("no trigger")
            rows[trigger] = state
        }
        override suspend fun delete(trigger: FallbackTrigger) {
            rows.remove(trigger)
        }
        override suspend fun findAllActive(now: Instant): List<FallbackState> =
            rows.values.filter { it.expiresAt == null || it.expiresAt!! > now }
        override suspend fun deleteExpired(now: Instant): Int {
            deleteExpiredCalls++
            val expired = rows.entries.filter { (_, s) -> s.expiresAt != null && s.expiresAt!! <= now }
            expired.forEach { rows.remove(it.key) }
            return expired.size
        }
    }

    @Test
    fun `activate persists row to repo`() = runTest {
        val repo = FakeRepo()
        val reg = FallbackStateRegistry(repo)
        reg.activate(FallbackTrigger.DAILY_LOSS_EXCEEDED)
        assertTrue(repo.rows.containsKey(FallbackTrigger.DAILY_LOSS_EXCEEDED))
    }

    @Test
    fun `deactivate removes row from repo`() = runTest {
        val repo = FakeRepo()
        val reg = FallbackStateRegistry(repo)
        reg.activate(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
        reg.deactivate(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
        assertFalse(repo.rows.containsKey(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE))
    }

    @Test
    fun `loadFromDb restores active states from repo`() = runTest {
        val repo = FakeRepo()
        val reg1 = FallbackStateRegistry(repo)
        reg1.activate(FallbackTrigger.DAILY_LOSS_EXCEEDED)
        reg1.activate(FallbackTrigger.INSUFFICIENT_OUTCOMES)

        // Fresh registry sharing the same repo mimics a restart.
        val reg2 = FallbackStateRegistry(repo)
        reg2.loadFromDb()
        val triggers = reg2.activeStates().mapNotNull { it.trigger }.toSet()
        assertTrue(triggers.contains(FallbackTrigger.DAILY_LOSS_EXCEEDED))
        assertTrue(triggers.contains(FallbackTrigger.INSUFFICIENT_OUTCOMES))
    }

    @Test
    fun `loadFromDb sweeps expired rows from repo`() = runTest {
        val repo = FakeRepo()
        // Seed an expired row directly.
        val expiredState = FallbackState(
            mode = com.marketdump.core.model.FallbackMode.RISK_ONLY,
            trigger = FallbackTrigger.AI_PROVIDERS_UNAVAILABLE,
            activatedAt = Instant.fromEpochMilliseconds(1),
            expiresAt = Instant.fromEpochMilliseconds(2),
        )
        repo.rows[FallbackTrigger.AI_PROVIDERS_UNAVAILABLE] = expiredState

        val reg = FallbackStateRegistry(repo)
        reg.loadFromDb()

        assertEquals(1, repo.deleteExpiredCalls)
        assertFalse(repo.rows.containsKey(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE))
        assertTrue(reg.activeStates().isEmpty())
    }

    @Test
    fun `activeStates sweeps in-memory expired row from repo too`() = runTest {
        val repo = FakeRepo()
        val reg = FallbackStateRegistry(repo)
        // Activate with a 1 ms expiry so the next activeStates() call sees it as expired.
        reg.activate(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE, durationMs = 1)
        Thread.sleep(5)
        val states = reg.activeStates()
        assertTrue(states.isEmpty(), "expired state should be filtered")
        assertFalse(
            repo.rows.containsKey(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE),
            "repo row should be swept when activeStates() detects expiry",
        )
    }

    @Test
    fun `LOSS_CLUSTERING maps to TRADING_HALTED and survives restart`() = runTest {
        val repo = FakeRepo()
        val reg1 = FallbackStateRegistry(repo)
        reg1.activate(FallbackTrigger.LOSS_CLUSTERING, durationMs = 3_600_000)
        assertTrue(
            reg1.activeStates().any {
                it.trigger == FallbackTrigger.LOSS_CLUSTERING &&
                    it.mode == com.marketdump.core.model.FallbackMode.TRADING_HALTED
            },
        )
        assertTrue(reg1.isTradingHalted())

        // Restart: a fresh registry sharing the repo restores the durable halt as TRADING_HALTED.
        val reg2 = FallbackStateRegistry(repo)
        reg2.loadFromDb()
        assertTrue(
            reg2.activeStates().any {
                it.trigger == FallbackTrigger.LOSS_CLUSTERING &&
                    it.mode == com.marketdump.core.model.FallbackMode.TRADING_HALTED
            },
        )
        assertTrue(reg2.isTradingHalted())
    }
}
