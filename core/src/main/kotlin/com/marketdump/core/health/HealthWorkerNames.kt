package com.marketdump.core.health

/**
 * Canonical worker names for heartbeat recording + readiness/watchdog gating.
 *
 * Loop 20: moved from `app` into `core` so the bybit `PositionReconciler` can reference its own
 * name without a reverse (bybit→app) module dependency. There must be NO duplicate copy left in app.
 */
object HealthWorkerNames {
    const val ANALYSIS_CYCLE = "analysis-cycle"
    const val OUTCOME_RECONCILIATION = "outcome-reconciliation"
    const val SELF_CALIBRATION = "self-calibration"
    const val MARKET_EVENT_PERSISTENCE = "market-event-persistence"
    const val TELEMETRY_RETENTION = "telemetry-retention"
    const val POSITION_RECONCILER = "position-reconciler" // Loop 20 — server-time sync + exchange position reconcile (5-min)

    // Eval-only (B.P0′) — deliberately EXCLUDED from readiness/watchdog gating: a disabled/idle scorer
    // must not 503 readiness or trip the watchdog. Heartbeat is observability-only.
    const val NONACTION_SCORING = "nonaction-scoring"
}
