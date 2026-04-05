package com.marketdump.strategy

import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * In-memory fallback state tracking (ADR-001 §10.2).
 * Lost on restart — acceptable for paper trading. Persist to DB before Phase 4 (live).
 */
internal class FallbackStateRegistry {

    private val mutex = Mutex()
    private val states = mutableMapOf<FallbackTrigger, FallbackState>()

    suspend fun activate(trigger: FallbackTrigger, durationMs: Long? = null) = mutex.withLock {
        val now = Clock.System.now()
        val expiresAt = durationMs?.let { now + it.milliseconds }
        val mode = triggerToMode(trigger)
        states[trigger] = FallbackState(
            mode = mode,
            trigger = trigger,
            activatedAt = now,
            expiresAt = expiresAt,
            description = "$trigger activated at $now",
        )
        logger.warn { "Fallback activated: $trigger → $mode (expires: ${expiresAt ?: "manual"})" }
    }

    suspend fun deactivate(trigger: FallbackTrigger) = mutex.withLock {
        states.remove(trigger)
        logger.info { "Fallback deactivated: $trigger" }
    }

    suspend fun activeStates(): List<FallbackState> = mutex.withLock {
        val now = Clock.System.now()
        // Remove expired states
        states.entries.removeAll { (_, state) ->
            val expires = state.expiresAt
            expires != null && expires < now
        }
        states.values.toList()
    }

    suspend fun isTradingHalted(): Boolean =
        activeStates().any { it.mode == FallbackMode.TRADING_HALTED }
}

private fun triggerToMode(trigger: FallbackTrigger): FallbackMode = when (trigger) {
    FallbackTrigger.DAILY_LOSS_EXCEEDED -> FallbackMode.TRADING_HALTED
    FallbackTrigger.WEEKLY_LOSS_EXCEEDED -> FallbackMode.TRADING_HALTED
    FallbackTrigger.INSUFFICIENT_OUTCOMES -> FallbackMode.FROZEN_POLICY
    FallbackTrigger.CALIBRATION_DRIFT -> FallbackMode.FROZEN_POLICY
    FallbackTrigger.AI_PROVIDERS_UNAVAILABLE -> FallbackMode.RISK_ONLY
    FallbackTrigger.DATA_SOURCE_UNAVAILABLE -> FallbackMode.DEGRADED_DATA
    FallbackTrigger.EXCHANGE_INCIDENT -> FallbackMode.ALERT_ONLY
    FallbackTrigger.LIVE_UNDERPERFORMS_PAPER -> FallbackMode.TRADING_HALTED
}
