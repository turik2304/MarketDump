package com.marketdump.strategy

import com.marketdump.core.api.FallbackStateRepository
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * In-memory fallback state tracking (ADR-001 §10.2), backed by
 * [FallbackStateRepository] for restart durability (Phase 3b-ops).
 *
 * DB is the durability store; the in-memory map is the hot read path.
 * Expired states are dropped both on boot ([loadFromDb]) and when
 * [activeStates] detects the in-memory expiry — the DB row is deleted
 * under the same lock so the table stays bounded without a background job.
 */
class FallbackStateRegistry(
    private val repo: FallbackStateRepository,
    private val telemetry: TelemetryEmitter? = null,
) {

    private val mutex = Mutex()
    private val states = mutableMapOf<FallbackTrigger, FallbackState>()

    /**
     * Restore durable state before workers start. Sweeps expired rows too
     * so the table doesn't grow unbounded across reboots.
     */
    suspend fun loadFromDb() = mutex.withLock {
        val now = Clock.System.now()
        val purged = repo.deleteExpired(now)
        if (purged > 0) logger.info { "FallbackStateRegistry: swept $purged expired rows on boot" }
        states.clear()
        repo.findAllActive(now).forEach { state ->
            val trigger = state.trigger ?: return@forEach
            states[trigger] = state
        }
        if (states.isNotEmpty()) {
            logger.warn { "FallbackStateRegistry: restored ${states.size} active states from DB: ${states.keys}" }
        } else {
            logger.info { "FallbackStateRegistry: no active states to restore" }
        }
    }

    suspend fun activate(trigger: FallbackTrigger, durationMs: Long? = null): Unit = mutex.withLock {
        val now = Clock.System.now()
        val expiresAt = durationMs?.let { now + it.milliseconds }
        val mode = triggerToMode(trigger)
        val state = FallbackState(
            mode = mode,
            trigger = trigger,
            activatedAt = now,
            expiresAt = expiresAt,
            description = "$trigger activated at $now",
        )
        states[trigger] = state
        repo.upsert(state)
        logger.warn { "Fallback activated: $trigger → $mode (expires: ${expiresAt ?: "manual"})" }
        telemetry?.event(
            eventType = "FALLBACK_ACTIVATED",
            severity = Severity.WARN,
            message = "Fallback activated: $trigger → $mode",
            attrs = buildMap {
                put("trigger", trigger.name)
                put("mode", mode.name)
                expiresAt?.let { put("expiresAt", it.toString()) }
                durationMs?.let { put("durationMs", it.toString()) }
            },
        )
    }

    suspend fun deactivate(trigger: FallbackTrigger): Unit = mutex.withLock {
        states.remove(trigger)
        repo.delete(trigger)
        logger.info { "Fallback deactivated: $trigger" }
        telemetry?.event(
            eventType = "FALLBACK_DEACTIVATED",
            severity = Severity.INFO,
            message = "Fallback deactivated: $trigger",
            attrs = mapOf("trigger" to trigger.name),
        )
    }

    suspend fun activeStates(): List<FallbackState> = mutex.withLock {
        val now = Clock.System.now()
        val expiredTriggers = states.entries
            .filter { (_, state) -> val e = state.expiresAt; e != null && e < now }
            .map { it.key }
        for (trigger in expiredTriggers) {
            states.remove(trigger)
            runCatching { repo.delete(trigger) }.onFailure {
                logger.warn(it) { "Failed to delete expired fallback row for $trigger" }
            }
        }
        states.values.toList()
    }

    suspend fun isTradingHalted(): Boolean =
        activeStates().any { it.mode == FallbackMode.TRADING_HALTED }
}

private fun triggerToMode(trigger: FallbackTrigger): FallbackMode = when (trigger) {
    FallbackTrigger.DAILY_LOSS_EXCEEDED -> FallbackMode.TRADING_HALTED
    FallbackTrigger.WEEKLY_LOSS_EXCEEDED -> FallbackMode.TRADING_HALTED
    FallbackTrigger.LOSS_CLUSTERING -> FallbackMode.TRADING_HALTED
    FallbackTrigger.INSUFFICIENT_OUTCOMES -> FallbackMode.FROZEN_POLICY
    FallbackTrigger.CALIBRATION_DRIFT -> FallbackMode.FROZEN_POLICY
    FallbackTrigger.AI_PROVIDERS_UNAVAILABLE -> FallbackMode.RISK_ONLY
    FallbackTrigger.DATA_SOURCE_UNAVAILABLE -> FallbackMode.DEGRADED_DATA
    FallbackTrigger.EXCHANGE_INCIDENT -> FallbackMode.ALERT_ONLY
    FallbackTrigger.LIVE_UNDERPERFORMS_PAPER -> FallbackMode.TRADING_HALTED
}

/**
 * No-op repository used when tests don't care about persistence. Mirrors the
 * historical in-memory-only behavior of [FallbackStateRegistry].
 */
internal object InMemoryFallbackStateRepository : FallbackStateRepository {
    override suspend fun upsert(state: FallbackState) = Unit
    override suspend fun delete(trigger: FallbackTrigger) = Unit
    override suspend fun findAllActive(now: Instant): List<FallbackState> = emptyList()
    override suspend fun deleteExpired(now: Instant): Int = 0
}
