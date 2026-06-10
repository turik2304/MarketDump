package com.marketdump.core.model.telemetry

/**
 * Canonical catalog of telemetry event types (Phase 3c-telemetry §3c.5).
 *
 * Stored as a free-form `varchar` in `telemetry_events.event_type` rather than an
 * enum so the watchdog (Phase 3d) can scan new types without schema migration.
 * This object exists so call sites have a compile-time-checked reference instead
 * of stringly-typed literals.
 */
object EventType {
    // --- AnalysisCycleWorker ---
    const val CYCLE_STARTED = "CYCLE_STARTED"
    const val CYCLE_COMPLETED = "CYCLE_COMPLETED"
    const val CYCLE_SKIPPED_ZERO_EQUITY = "CYCLE_SKIPPED_ZERO_EQUITY"
    const val CYCLE_SKIPPED_SPEND_CAP = "CYCLE_SKIPPED_SPEND_CAP"
    const val CYCLE_SKIPPED_POSITIONS_UNAVAILABLE = "CYCLE_SKIPPED_POSITIONS_UNAVAILABLE" // open-positions read failed → skip (never treat a failed read as a flat account)
    const val PROVIDER_FAILED = "PROVIDER_FAILED"
    const val PROVIDER_RESPONSE_REPAIRED = "PROVIDER_RESPONSE_REPAIRED" // parse tolerated non-JSON wrapping (e.g. stray trailing brace); provider vote kept
    const val AI_SPEND_CAP_REACHED = "AI_SPEND_CAP_REACHED"
    const val AI_CALL_LATENCY = "AI_CALL_LATENCY"
    const val TRADE_EXECUTED = "TRADE_EXECUTED"
    const val TRADE_REJECTED = "TRADE_REJECTED"
    const val LATE_CLOSE_DETECTED = "LATE_CLOSE_DETECTED"

    // --- OutcomeReconciliationWorker ---
    const val OUTCOME_RECONCILED = "OUTCOME_RECONCILED"
    const val ORPHAN_CLOSED = "ORPHAN_CLOSED" // legacy (pre-C.P0′ fabricated 0-PnL orphan); kept for historical rows
    const val ORPHAN_STILL_OPEN = "ORPHAN_STILL_OPEN" // past orphan window but still OPEN on exchange — not closed, no outcome
    const val ORPHAN_MARKED_CLOSED_NO_OUTCOME = "ORPHAN_MARKED_CLOSED_NO_OUTCOME" // no close + no live position — closed with no fabricated outcome
    const val ORPHAN_FLAT_GRACE_DEFERRED = "ORPHAN_FLAT_GRACE_DEFERRED" // flat+unmatched past the orphan window — terminal close deferred while closed-pnl may still surface

    // --- NonActionScoringWorker (B.P0′ — counterfactual scoring / OPE-lite) ---
    const val NONACTION_OPE_SUMMARY = "NONACTION_OPE_SUMMARY"   // per-cycle aggregate of rejected-trade value under the exit policy

    // --- SelfCalibrationWorker ---
    const val CALIBRATION_SNAPSHOT_WRITTEN = "CALIBRATION_SNAPSHOT_WRITTEN"

    // --- FallbackStateRegistry ---
    const val FALLBACK_ACTIVATED = "FALLBACK_ACTIVATED"
    const val FALLBACK_DEACTIVATED = "FALLBACK_DEACTIVATED"

    // --- AntiWhipsawRestraint (Loop 25 — loss-clustering circuit breaker + per-symbol post-STOP_LOSS cooldown) ---
    const val ANTI_WHIPSAW_SYMBOL_COOLDOWN_BLOCKED = "ANTI_WHIPSAW_SYMBOL_COOLDOWN_BLOCKED" // flat-symbol OPEN blocked: symbol still in its post-STOP_LOSS cooldown
    const val ANTI_WHIPSAW_GLOBAL_TRIPPED = "ANTI_WHIPSAW_GLOBAL_TRIPPED"                   // stop cluster ≥ threshold → LOSS_CLUSTERING/TRADING_HALTED armed
    const val ANTI_WHIPSAW_GLOBAL_BLOCKED = "ANTI_WHIPSAW_GLOBAL_BLOCKED"                   // AnalysisCycleWorker observed BlockedByFallback(LOSS_CLUSTERING): an OPEN was suppressed by the global halt

    // --- MarketEventPersistenceWorker (hot path) ---
    const val PERSISTENCE_FLUSH = "PERSISTENCE_FLUSH"
    const val PERSISTENCE_RETRY_EXHAUSTED = "PERSISTENCE_RETRY_EXHAUSTED"

    // --- PipelineCoordinator ---
    const val COLLECTOR_STARTED = "COLLECTOR_STARTED"
    const val COLLECTOR_STOPPED = "COLLECTOR_STOPPED"
    const val COLLECTOR_RESTARTED = "COLLECTOR_RESTARTED"

    // --- BybitWsClient ---
    const val WS_DISCONNECTED = "WS_DISCONNECTED"
    const val WS_RECONNECTED = "WS_RECONNECTED"

    // --- SantimentGraphQlClient ---
    const val SANTIMENT_RATE_LIMITED = "SANTIMENT_RATE_LIMITED"
    const val SANTIMENT_CIRCUIT_OPEN = "SANTIMENT_CIRCUIT_OPEN"
    const val SANTIMENT_QUOTA_PRESSURE = "SANTIMENT_QUOTA_PRESSURE"
    const val SANTIMENT_QUOTA_EXHAUSTED = "SANTIMENT_QUOTA_EXHAUSTED"
    const val SANTIMENT_SOFT_DEGRADE_ACTIVATED = "SANTIMENT_SOFT_DEGRADE_ACTIVATED"
    const val SANTIMENT_SOFT_DEGRADE_DEACTIVATED = "SANTIMENT_SOFT_DEGRADE_DEACTIVATED"
    const val SANTIMENT_SLUG_UNMAPPED = "SANTIMENT_SLUG_UNMAPPED"

    // --- HealthHttpServer ---
    const val READYZ_TRANSITION = "READYZ_TRANSITION"

    // --- Application lifecycle ---
    const val APP_STARTED = "APP_STARTED"
    const val APP_SHUTDOWN_REQUESTED = "APP_SHUTDOWN_REQUESTED"

    // --- Worker supervision / liveness watchdog (Loop 20 — after the 2026-06-04 silent-wedge) ---
    const val WORKER_LOOP_TERMINATED = "WORKER_LOOP_TERMINATED" // a supervised worker loop exited (reason=fatal|cancelled|normal)
    const val WORKER_STALE_FATAL = "WORKER_STALE_FATAL"         // watchdog: a critical worker is stale → process exitProcess(1)
    const val WORKER_WATCHDOG_STARTED = "WORKER_WATCHDOG_STARTED"
}
