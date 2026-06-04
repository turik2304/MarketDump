package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.health.HealthWorkerNames
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkerHealthPolicyTest {

    @Test
    fun `default config monitors all enabled workers but never nonaction-scoring`() {
        val names = WorkerHealthPolicy(AppConfig.DEFAULT).monitoredWorkers().map { it.name }
        assertTrue(
            names.containsAll(
                listOf(
                    HealthWorkerNames.MARKET_EVENT_PERSISTENCE,
                    HealthWorkerNames.POSITION_RECONCILER,
                    HealthWorkerNames.ANALYSIS_CYCLE,
                    HealthWorkerNames.OUTCOME_RECONCILIATION,
                    HealthWorkerNames.SELF_CALIBRATION,
                    HealthWorkerNames.TELEMETRY_RETENTION,
                ),
            ),
        )
        assertFalse(names.contains(HealthWorkerNames.NONACTION_SCORING)) // eval-only, never gated
    }

    @Test
    fun `disabled workers are excluded so they can't read as permanently stale`() {
        val cfg = AppConfig.DEFAULT.copy(
            analysisEnabled = false,
            selfCalibrationEnabled = false,
            telemetryDbEnabled = false,
        )
        val names = WorkerHealthPolicy(cfg).monitoredWorkers().map { it.name }
        assertFalse(names.contains(HealthWorkerNames.ANALYSIS_CYCLE))
        assertFalse(names.contains(HealthWorkerNames.SELF_CALIBRATION))
        assertFalse(names.contains(HealthWorkerNames.TELEMETRY_RETENTION))
        assertTrue(names.contains(HealthWorkerNames.MARKET_EVENT_PERSISTENCE)) // always-on hot path
    }

    @Test
    fun `critical set is every monitored worker (fast hot-path + analysis + daily), only eval excluded`() {
        val critical = WorkerHealthPolicy(AppConfig.DEFAULT).criticalWorkers().map { it.name }
        assertTrue(critical.contains(HealthWorkerNames.MARKET_EVENT_PERSISTENCE))
        assertTrue(critical.contains(HealthWorkerNames.OUTCOME_RECONCILIATION))
        assertTrue(critical.contains(HealthWorkerNames.ANALYSIS_CYCLE))
        assertTrue(critical.contains(HealthWorkerNames.POSITION_RECONCILER)) // spec: a dead reconciler self-heals
        assertTrue(critical.contains(HealthWorkerNames.SELF_CALIBRATION)) // spec: daily workers are critical too
        assertTrue(critical.contains(HealthWorkerNames.TELEMETRY_RETENTION))
        assertFalse(critical.contains(HealthWorkerNames.NONACTION_SCORING)) // eval-only — never gated
    }
}
