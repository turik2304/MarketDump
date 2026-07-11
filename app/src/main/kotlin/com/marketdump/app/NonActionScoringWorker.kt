package com.marketdump.app

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.logging.LoggingContext
import com.marketdump.core.model.ExitKind
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

private const val MAX_KLINES_PER_FETCH = 1000  // Bybit /v5/market/kline page cap
private const val ATR_CANDLE_SLACK = 5         // extra pre-entry candles so the close-time filter still leaves period+1

/**
 * B.P0′ — NonAction counterfactual scorer / OPE-lite. **EVAL-ONLY.**
 *
 * Each rejected trade (a `non_actions` row) recorded its would-be entry. This worker estimates what that
 * trade WOULD have returned under the **current production exit policy**, backfilling
 * `non_actions.hypothetical_outcome_percent` + `reviewed_at`, then emits a per-cycle aggregate so we can see
 * whether the 0.6 consensus gate is rejecting trades that would have been profitable.
 *
 * It changes NOTHING about trading: no [com.marketdump.core.api.TradeExecutor], no order placement, no change
 * to the gate or to ATR exits. It only reads klines (public market data) and reads/writes the `non_actions`
 * table. It reuses the production lookahead-free simulator [ExitRuleBacktestRunner] (config-only deps) so the
 * counterfactual is exactly the geometry the live bot would have traded.
 *
 * Lookahead-free by construction:
 *  - Pre-entry ATR uses only candles fully closed by the decision instant (`c.start + atrIntervalMs <= t`) —
 *    `KlineProvider.endTimeMs` only bounds returned rows, so the close-time filter is mandatory.
 *  - The forward path uses only candles that start at/after `t` and fully close by `t + horizon`.
 *  - Only matured rows (`t < now − horizon`) are fetched, so the whole window is in the closed past.
 *
 * Skip classification (so the batch never starves on unscoreable rows):
 *  - terminal (`markReviewed`, outcome left null): non-positive entry / non-directional row; primary-interval
 *    ATR unavailable (we don't reproduce production's multi-interval ATR fallback, so we never fabricate a
 *    plan); matured row with no forward klines (data genuinely absent).
 *  - transient (row left untouched → retried next cycle): a kline-provider exception.
 */
internal class NonActionScoringWorker(
    private val config: AppConfig,
    private val nonActionRepo: NonActionRepository,
    private val klineProvider: KlineProvider,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val telemetry: TelemetryEventLogger? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    // Reuse the production lookahead-free simulator. Constructor deps are config + klineProvider ONLY — no
    // executor, no order path. We do our own fetching (B.P0′-safe windows) and use only its pure methods.
    private val sim = ExitRuleBacktestRunner(config, klineProvider)

    fun start() {
        if (!config.nonActionScoringEnabled) {
            logger.info { "NonAction scoring worker disabled (nonActionScoringEnabled=false)" }
            return
        }
        logger.info {
            "NonAction scoring worker started (interval=${config.nonActionScoringIntervalMinutes}min, " +
                "horizon=${config.nonActionScoringHorizonHours}h, pathInterval=${config.nonActionScoringPathInterval}, " +
                "maxAge=${config.nonActionScoringMaxAgeHours}h, batch=${config.nonActionScoringBatchSize}, " +
                "exitAtr=${config.exitAtrEnabled})"
        }
        // Loop 20: supervised fixed-delay boundary.
        launchFixedDelayLoop(
            scope,
            HealthWorkerNames.NONACTION_SCORING,
            heartbeat,
            telemetry,
            intervalMillis = { config.nonActionScoringIntervalMinutes.minutes.inWholeMilliseconds },
        ) { cycleMutex.withLock { runCycleSafe() } }
    }

    fun stop() {
        scope.cancel()
        logger.info { "NonAction scoring worker stopped" }
    }

    internal suspend fun runCycleSafe() {
        heartbeat?.recordAttempt(HealthWorkerNames.NONACTION_SCORING)
        runSuspendCatching {
            LoggingContext.withContext(LoggingContext.WORKER to HealthWorkerNames.NONACTION_SCORING) {
                runCycle()
            }
        }.onSuccess {
            heartbeat?.recordSuccess(HealthWorkerNames.NONACTION_SCORING)
        }.onFailure { e ->
            heartbeat?.recordFailure(HealthWorkerNames.NONACTION_SCORING, e)
            logger.error(e) { "NonAction scoring cycle failed" }
        }
    }

    internal suspend fun runCycle(now: Instant = Clock.System.now()) {
        val horizon = config.nonActionScoringHorizonHours.hours
        val horizonMs = horizon.inWholeMilliseconds
        val maturedBefore = now - horizon
        val notOlderThan = now - config.nonActionScoringMaxAgeHours.hours
        val rows = nonActionRepo.findUnscored(maturedBefore, notOlderThan, config.nonActionScoringBatchSize)
        if (rows.isEmpty()) return

        var scored = 0
        var sumPct = 0.0
        var profitable = 0
        var both = 0
        var terminalSkipped = 0
        var transientSkipped = 0

        for (row in rows) {
            runSuspendCatching {
                when (val result = scoreRow(row, horizonMs)) {
                    is ScoreResult.Scored -> {
                        nonActionRepo.updateOutcome(row.id, result.pct, now)
                        scored++
                        sumPct += result.pct
                        if (result.pct > 0.0) profitable++
                        if (result.both) both++
                        logger.debug {
                            "Scored non-action ${row.id} ${row.symbol} ${row.consideredDirection} " +
                                "(${row.rejectionReason}) → ${"%.3f".format(result.pct)}% [${result.touch}]"
                        }
                    }
                    ScoreResult.TerminalSkip -> {
                        nonActionRepo.markReviewed(row.id, now)
                        terminalSkipped++
                    }
                }
            }.onFailure { e ->
                // A kline-provider error for ONE row must not abort the batch — leave the row untouched
                // (reviewed_at stays null) so it retries next cycle. runSuspendCatching rethrows
                // CancellationException, so a shutdown stops the batch immediately instead of skipping every row.
                transientSkipped++
                logger.warn(e) { "NonAction scoring failed for ${row.id} (${row.symbol}); leaving for retry" }
            }
        }

        // OPE-lite summary. Guard divide-by-zero when nothing scored this cycle.
        val attrs = linkedMapOf(
            "scored" to scored.toString(),
            "terminalSkipped" to terminalSkipped.toString(),
            "transientSkipped" to transientSkipped.toString(),
            "batchSize" to config.nonActionScoringBatchSize.toString(),
        )
        if (scored > 0) {
            attrs["avgHypotheticalPct"] = "%.4f".format(sumPct / scored)
            attrs["pctProfitable"] = "%.4f".format(profitable.toDouble() / scored)
            attrs["bothRatePct"] = "%.4f".format(both.toDouble() / scored * 100.0)
        }
        telemetry?.event(
            eventType = EventType.NONACTION_OPE_SUMMARY,
            severity = Severity.INFO,
            message = "NonAction OPE summary: scored=$scored terminalSkip=$terminalSkipped transientSkip=$transientSkipped",
            attrs = attrs,
        )
        logger.info {
            "NonAction scoring cycle: scored=$scored terminalSkip=$terminalSkipped transientSkip=$transientSkipped" +
                if (scored > 0) " avgPct=${"%.3f".format(sumPct / scored)} profitable=$profitable/$scored both=$both" else ""
        }
    }

    /** Counterfactual score for one row, or a skip classification. Throws only on kline-provider errors. */
    private suspend fun scoreRow(row: NonActionRecord, horizonMs: Long): ScoreResult {
        val direction = row.consideredDirection
        val entry = row.hypotheticalEntryPrice
        // Only a directional row with a positive would-be entry is scoreable.
        if (entry <= 0.0 || (direction != SignalDirection.LONG && direction != SignalDirection.SHORT)) {
            return ScoreResult.TerminalSkip
        }
        val tMs = row.timestamp.toEpochMilliseconds()
        val pathIntervalMs = intervalToMs(config.nonActionScoringPathInterval) ?: return ScoreResult.TerminalSkip

        // (1) Exit plan — mirror the production exit policy (exitAtrEnabled + exitAtrFallbackToFixed).
        val plan: ExitRuleBacktestRunner.ExitPlan = if (config.exitAtrEnabled) {
            val atrIntervalMs = intervalToMs(config.exitAtrInterval)
            val preEntry = if (atrIntervalMs == null) {
                emptyList()
            } else {
                klineProvider.getKlines(row.symbol, config.exitAtrInterval, config.exitAtrPeriod + ATR_CANDLE_SLACK, endTimeMs = tMs)
                    // Lookahead-safe: keep only candles fully CLOSED by the decision instant.
                    .filter { it.confirmed && it.timestamp.toEpochMilliseconds() + atrIntervalMs <= tMs }
            }
            // Primary-interval ATR only: atrPlanFor builds a single-interval snapshot, so it does NOT reproduce
            // production AtrExitPlanner's rare multi-interval fallback. When the primary interval is insufficient
            // we cannot tell whether production would have planned from a fallback interval or fallen back to
            // fixed, so we NEVER fabricate a plan — terminal-skip the row (atrPrimaryUnavailable).
            sim.atrPlanFor(direction, entry, preEntry) ?: return ScoreResult.TerminalSkip
        } else {
            sim.fixedPlanFor(direction, entry)
        }

        // (2) Forward path — starts at/after t, fully closes by t+horizon; defensively confirmed-only.
        // AppConfig.init rejects any horizon/pathInterval needing > MAX_KLINES_PER_FETCH candles using this exact
        // computation, so coerceAtMost is a guaranteed no-op safety net — it can never silently truncate.
        val pathLimit = (ceil(horizonMs.toDouble() / pathIntervalMs).toInt() + ATR_CANDLE_SLACK)
            .coerceAtMost(MAX_KLINES_PER_FETCH)
        val path = klineProvider
            .getKlines(row.symbol, config.nonActionScoringPathInterval, pathLimit, startTimeMs = tMs, endTimeMs = tMs + horizonMs)
            .filter {
                it.confirmed &&
                    it.timestamp.toEpochMilliseconds() >= tMs &&
                    it.timestamp.toEpochMilliseconds() + pathIntervalMs <= tMs + horizonMs
            }
        if (path.isEmpty()) return ScoreResult.TerminalSkip // matured row with no forward klines → never scoreable

        // (3) First-touch walk; pessimistic Both→SL; Unresolved marks to the window-end close.
        val touch = sim.simulate(direction, entry, plan, path)
        val exitPrice: Double
        val both: Boolean
        val label: String
        val exitKind: ExitKind
        when (touch) {
            is ExitRuleBacktestRunner.Touch.Tp -> { exitPrice = plan.targetPrice; both = false; label = "TP"; exitKind = ExitKind.TP }
            is ExitRuleBacktestRunner.Touch.Sl -> { exitPrice = plan.stopLossPrice; both = false; label = "SL"; exitKind = ExitKind.SL }
            is ExitRuleBacktestRunner.Touch.Both -> { exitPrice = plan.stopLossPrice; both = true; label = "BOTH"; exitKind = ExitKind.SL }
            is ExitRuleBacktestRunner.Touch.Unresolved -> { exitPrice = touch.markPrice; both = false; label = "UNRESOLVED"; exitKind = ExitKind.UNRESOLVED }
        }
        val pct = sim.netPnlPercent(direction, entry, exitPrice, exitKind)
        return ScoreResult.Scored(pct, both, label)
    }

    /** Interval code → milliseconds (numeric minute codes plus D/W). "M" (calendar month) is unsupported → null. */
    private fun intervalToMs(code: String): Long? = when (code) {
        "D" -> 1_440L * 60_000L
        "W" -> 10_080L * 60_000L
        "M" -> null
        else -> code.toLongOrNull()?.takeIf { it > 0 }?.times(60_000L)
    }

    private sealed interface ScoreResult {
        data class Scored(val pct: Double, val both: Boolean, val touch: String) : ScoreResult
        data object TerminalSkip : ScoreResult
    }
}
