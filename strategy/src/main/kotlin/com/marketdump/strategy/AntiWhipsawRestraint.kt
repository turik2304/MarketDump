package com.marketdump.strategy

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Loop 25 anti-whipsaw restraint (flag-gated, PAPER+DEMO only). Two coupled OPEN-side guards built on
 * the existing durable [FallbackStateRegistry] + [DecisionOutcome] history — it never touches exits,
 * closes, or the frozen ATR geometry (ADR-006 §4.1):
 *
 *  1. **Per-symbol close-anchored cooldown** ([symbolCooldownActive]): after a STOP_LOSS close, block
 *     new OPENs on that symbol until `closedAt + cooldown`. Distinct from the open-anchored
 *     [AppConfig.cooldownMinutes] (left untouched) — this one actually fires after a stop.
 *  2. **Global loss-clustering circuit breaker** ([onOutcome]/[recompute]): when `≥ stopCountThreshold`
 *     STOP_LOSS closes fall inside the lookback window, arm [FallbackTrigger.LOSS_CLUSTERING]
 *     (→ `TRADING_HALTED`) until `latestStop.closedAt + cooldown`, then auto-clear. `TRADING_HALTED`
 *     blocks OPENs and allows CLOSES for free ([RiskManagerImpl] `blocksAction`), and is enforced at
 *     `DecisionEngineImpl`'s open fallback gate — so `assess()` only needs the per-symbol rule.
 *
 * Activation is anchored to the cluster's latest close (`closedAt + cooldown`), NOT `now + cooldown`,
 * so an already-cooled cluster can never re-trip when [recompute] runs every reconciliation cycle.
 * Windows are expressed in analysis cycles, so they track the deployed cadence automatically.
 *
 * Thread-safety: [recompute] is the only mutator of [lastArmedAnchor] and is guarded by [mutex] so its
 * read-check-arm is atomic even though it is reachable from two call sites ([RiskManager.recordOutcome]
 * and [RiskManager.recomputeLossFallbacks]). [symbolCooldownActive] is read-only and lock-free.
 */
class AntiWhipsawRestraint(
    private val config: AppConfig,
    private val outcomeRepo: DecisionOutcomeRepository,
    private val decisionRepo: DecisionRepository,
    private val fallbackRegistry: FallbackStateRegistry,
    private val telemetry: TelemetryEmitter? = null,
) {
    private val cycle: Duration get() = config.analysisCycleIntervalMinutes.minutes
    private val lookback: Duration get() = cycle * config.antiWhipsawLookbackCycles
    private val cooldown: Duration get() = cycle * config.antiWhipsawCooldownCycles

    private val mutex = Mutex()

    // Cluster anchor (latest stop's closedAt) we last armed the breaker for. Lets [recompute] — which
    // runs every reconciliation cycle — no-op idempotently instead of re-upserting/re-emitting telemetry.
    // Mutated only under [mutex]; durable correctness lives in FallbackStateRegistry (restart-safe).
    private var lastArmedAnchor: Instant? = null

    /**
     * True when [symbol] closed via STOP_LOSS within the last [cooldown] and is therefore still locked
     * out of new OPENs. The symbol is resolved via [DecisionRepository.findById] because
     * [DecisionOutcome] carries none; a null/missing decision is skipped with a warn — a guard must
     * never fail the cycle.
     */
    suspend fun symbolCooldownActive(symbol: String): Boolean {
        if (!config.antiWhipsawEnabled) return false
        val now = Clock.System.now()
        // A STOP_LOSS for this symbol with closedAt >= now - cooldown means closedAt + cooldown >= now.
        val blocked = stopLossesSince(now - cooldown).any { resolveSymbol(it) == symbol }
        if (blocked) {
            telemetry?.event(
                eventType = EventType.ANTI_WHIPSAW_SYMBOL_COOLDOWN_BLOCKED,
                severity = Severity.INFO,
                message = "Anti-whipsaw: $symbol still in post-STOP_LOSS cooldown — OPEN blocked",
                attrs = mapOf(
                    "symbol" to symbol,
                    "cooldownCycles" to config.antiWhipsawCooldownCycles.toString(),
                ),
            )
        }
        return blocked
    }

    /** Hook from [RiskManager.recordOutcome]: a fresh close just persisted — re-evaluate the cluster. */
    suspend fun onOutcome(outcome: DecisionOutcome) {
        if (!config.antiWhipsawEnabled) return
        // Early-exit optimisation only: recompute() re-filters by STOP_LOSS/tradingMode itself, so it is
        // safe to call from any path — this just skips the repo query for closes that can't arm anything.
        if (outcome.exitReason != ExitReason.STOP_LOSS || outcome.tradingMode != config.tradingMode) return
        recompute()
    }

    /**
     * Restart-safe (re)evaluation of the global breaker from outcome history. Hooked from
     * [RiskManager.recomputeLossFallbacks] (every reconciliation cycle + boot). Idempotent: only
     * (re)arms when not already active or when a newer stop extends the cooldown.
     *
     * When the flag is OFF this CLEARS any durable `LOSS_CLUSTERING` halt (one restored by
     * [FallbackStateRegistry.loadFromDb] on boot, or armed before the flag was turned off) so disabling
     * the experiment is a true instant revert rather than leaving OPENs blocked until the old expiry.
     */
    suspend fun recompute(): Unit = mutex.withLock {
        if (!config.antiWhipsawEnabled) {
            if (fallbackRegistry.activeStates().any { it.trigger == FallbackTrigger.LOSS_CLUSTERING }) {
                fallbackRegistry.deactivate(FallbackTrigger.LOSS_CLUSTERING)
                logger.info { "Anti-whipsaw disabled — cleared durable LOSS_CLUSTERING halt (instant revert)" }
            }
            lastArmedAnchor = null
            return@withLock
        }
        val now = Clock.System.now()
        // Query back (lookback + cooldown) so restart recovery still finds a cluster whose latest stop is
        // within closedAt + cooldown even when cooldownCycles > lookbackCycles.
        val stops = stopLossesSince(now - (lookback + cooldown)).sortedByDescending { it.closedAt }
        // Find the NEWEST stop that is the tail of a still-active qualifying cluster. Scanning candidates
        // (not just the single latest stop) restores an earlier still-cooling cluster when a later
        // isolated stop sits outside its lookback window (cooldownCycles > lookbackCycles).
        val clusterTail = stops.firstOrNull { candidate ->
            candidate.closedAt + cooldown > now && clusterCountEndingAt(stops, candidate.closedAt) >= config.antiWhipsawStopCountThreshold
        } ?: return@withLock
        val expiresAt = clusterTail.closedAt + cooldown
        // Idempotent re-arm: if the halt is still active AND we already armed for this exact cluster
        // anchor, no-op. Compare the anchor, not expiry — activate()'s `now + durationMs` round-trip
        // truncates to whole ms, so an expiry check would always look "newer" and re-arm forever.
        val alreadyActive = fallbackRegistry.activeStates().any { it.trigger == FallbackTrigger.LOSS_CLUSTERING }
        if (alreadyActive && lastArmedAnchor == clusterTail.closedAt) return@withLock
        lastArmedAnchor = clusterTail.closedAt
        fallbackRegistry.activate(FallbackTrigger.LOSS_CLUSTERING, (expiresAt - now).inWholeMilliseconds)
        val clusterCount = clusterCountEndingAt(stops, clusterTail.closedAt)
        logger.warn {
            "Anti-whipsaw global breaker armed: $clusterCount STOP_LOSS within ${config.antiWhipsawLookbackCycles} " +
                "cycles → OPENs halted until $expiresAt"
        }
        telemetry?.event(
            eventType = EventType.ANTI_WHIPSAW_GLOBAL_TRIPPED,
            severity = Severity.WARN,
            message = "Anti-whipsaw global breaker armed: STOP_LOSS cluster detected",
            attrs = mapOf(
                "stopCount" to clusterCount.toString(),
                "threshold" to config.antiWhipsawStopCountThreshold.toString(),
                "lookbackCycles" to config.antiWhipsawLookbackCycles.toString(),
                "expiresAt" to expiresAt.toString(),
            ),
        )
    }

    /** Count of [stops] inside the lookback window ending at [tail] (inclusive of both bounds). */
    private fun clusterCountEndingAt(stops: List<DecisionOutcome>, tail: Instant): Int {
        val windowStart = tail - lookback
        return stops.count { it.closedAt >= windowStart && it.closedAt <= tail }
    }

    private suspend fun stopLossesSince(since: Instant): List<DecisionOutcome> =
        outcomeRepo.findSince(since)
            .filter { it.exitReason == ExitReason.STOP_LOSS && it.tradingMode == config.tradingMode }

    /**
     * Resolve the symbol for [outcome] via its decision. Returns null (skip, never crash) when the
     * decision is missing or the lookup throws — a historical outcome may have no surviving decision row.
     */
    private suspend fun resolveSymbol(outcome: DecisionOutcome): String? {
        val decision = runSuspendCatching { decisionRepo.findById(outcome.decisionId) }
            .getOrElse { e ->
                logger.warn(e) { "Anti-whipsaw: decision lookup failed for ${outcome.decisionId} — skipping (non-fatal)" }
                return null
            }
        if (decision == null) {
            logger.warn { "Anti-whipsaw: no decision row for outcome ${outcome.decisionId} — skipping (non-fatal)" }
        }
        return decision?.symbol
    }
}
