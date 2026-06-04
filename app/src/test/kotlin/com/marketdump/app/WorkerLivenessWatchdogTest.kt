package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.health.HealthWorkerNames
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class WorkerLivenessWatchdogTest {

    private val t0 = Instant.parse("2026-06-04T00:00:00Z")

    private fun watchdog(config: AppConfig, hb: WorkerHeartbeatRegistry, exit: (Int) -> Unit) =
        WorkerLivenessWatchdog(
            config = config,
            heartbeat = hb,
            policy = WorkerHealthPolicy(config),
            telemetry = null,
            clock = { t0 },
            exit = exit,
        )

    @Test
    fun `fires exitProcess(1) after N consecutive stale checks of a critical worker`() {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) }
        var exited: Int? = null
        val wd = watchdog(AppConfig.DEFAULT, hb) { exited = it }

        wd.checkOnce(t0) // fresh → no exit
        assertNull(exited)
        wd.checkOnce(t0 + 20.minutes) // stale, first observation → arm only
        assertNull(exited)
        wd.checkOnce(t0 + 20.minutes) // stale, confirmed → fire
        assertEquals(1, exited)
    }

    @Test
    fun `does not fire while critical workers are fresh`() {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) }
        var exited: Int? = null
        val wd = watchdog(AppConfig.DEFAULT, hb) { exited = it }
        repeat(5) { wd.checkOnce(t0 + 1.minutes) }
        assertNull(exited)
    }

    @Test
    fun `exit is one-shot even across many stale checks`() {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) } // alive, then stale
        var calls = 0
        val wd = watchdog(AppConfig.DEFAULT, hb) { calls++ }
        repeat(5) { wd.checkOnce(t0 + 20.minutes) }
        assertEquals(1, calls)
    }

    @Test
    fun `stop() claims the exit guard so a racing stale tick cannot exit during shutdown`() {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) }
        var exited: Int? = null
        val wd = watchdog(AppConfig.DEFAULT, hb) { exited = it }
        wd.stop() // intentional shutdown claims the one-shot guard
        repeat(3) { wd.checkOnce(t0 + 20.minutes) } // an in-flight stale tick must NOT exit during shutdown
        assertNull(exited)
    }

    @Test
    fun `never-recorded critical worker triggers an exit (fail-closed self-heal)`() {
        // A never-recorded critical worker (e.g. position-reconciler never started because the Bybit
        // collector failed in degraded mode) is unknown → stale → exit→restart self-heals it (spec).
        val hb = WorkerHeartbeatRegistry(now = { t0 }) // nothing ever recorded
        var exited: Int? = null
        val wd = watchdog(AppConfig.DEFAULT, hb) { exited = it }
        wd.checkOnce(t0) // unknown = stale, first observation → arm only
        assertNull(exited)
        wd.checkOnce(t0) // confirmed → fire
        assertEquals(1, exited)
    }

    @Test
    fun `tick pings the monitor when all critical workers are fresh`() = runBlocking {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) }
        var pings = 0
        val wd = WorkerLivenessWatchdog(
            config = AppConfig.DEFAULT,
            heartbeat = hb,
            policy = WorkerHealthPolicy(AppConfig.DEFAULT),
            telemetry = null,
            clock = { t0 },
            exit = {},
            monitorPinger = { pings++ },
        )
        wd.tick(t0)
        assertEquals(1, pings)
    }

    @Test
    fun `tick does not ping when a critical worker is stale`() = runBlocking {
        val hb = WorkerHeartbeatRegistry(now = { t0 })
        WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().forEach { hb.recordSuccess(it.name) }
        var pings = 0
        val wd = WorkerLivenessWatchdog(
            config = AppConfig.DEFAULT,
            heartbeat = hb,
            policy = WorkerHealthPolicy(AppConfig.DEFAULT),
            telemetry = null,
            clock = { t0 },
            exit = {},
            monitorPinger = { pings++ },
        )
        wd.tick(t0 + 20.minutes) // stale (first observation, no exit yet) → pings stop
        assertEquals(0, pings)
    }

    @Test
    fun `disabled workers are not in the critical set`() {
        val cfg = AppConfig.DEFAULT.copy(analysisEnabled = false, outcomeReconciliationEnabled = false)
        val critical = WorkerHealthPolicy(cfg).criticalWorkers().map { it.name }
        assertFalse(critical.contains(HealthWorkerNames.ANALYSIS_CYCLE))
        assertFalse(critical.contains(HealthWorkerNames.OUTCOME_RECONCILIATION))
        assertTrue(critical.contains(HealthWorkerNames.MARKET_EVENT_PERSISTENCE))
    }
}
