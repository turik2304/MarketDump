package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.api.SignalCalibrationEntry
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.logging.LoggingContext
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.strategy.ProviderVoteResolver
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.math.min
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

// Outcomes within ±HIT_RATE_FLAT_EPSILON_PCT of breakeven are "flat" and excluded
// from hit-rate numerator/denominator. They still count toward sampleCount and
// averagePnlPercent because fee-only losses and tiny reversal closes are real pnl
// signal, but their direction can't be classified cleanly. Initial coefficient per
// ADR-001 §11.5.2 ("retunable by follow-up spec without amending this section").
private const val HIT_RATE_FLAT_EPSILON_PCT = 0.2

// Trust-formula initial coefficients (ADR-001 §11.5.2).
private const val HIT_COMPONENT_WEIGHT = 0.7
private const val PNL_COMPONENT_WEIGHT = 0.3
private const val PNL_SATURATION_PCT = 5.0

/**
 * Daily UTC self-calibration worker (ADR-001 §11.5, Phase 3a).
 *
 * Reads settled outcomes from [DecisionOutcomeRepository], joins decisions →
 * analysis_results by `sourceCycleId`/`cycleId` to derive per-model directional
 * correctness via [ProviderVoteResolver] (shared with
 * [com.marketdump.strategy.DecisionEngineImpl], so the metric measures the same
 * vote the engine actually used), then writes:
 *
 * - [ModelPerformanceSnapshot] per modelId — consumed by DecisionEngineImpl for
 *   weighted consensus (§11.5.2).
 * - [SignalCalibrationEntry] per signalType — consumed by
 *   [com.marketdump.santiment.signal.CompositeSignalDetector] for signal
 *   confidence gating (§11.5.3).
 *
 * Both writes are reader-gated by [AppConfig.minOutcomesForSelfTeaching] (§11.5.1),
 * so below-threshold snapshots are persisted for audit trajectory but ignored by
 * decisions. Signal calibration updates existing entries only — it does not
 * bootstrap a signalType that has no prior [SignalCalibrationEntry], because the
 * worker doesn't know a signal's default confidence (that lives in the detector).
 *
 * Cadence: once per UTC midnight via delay-to-next-midnight (not a delay-loop,
 * which would drift by the cycle duration every day). A fixed `asOf` bucket keeps
 * reruns byte-identical — the worker is idempotent via unique `(modelId, measuredAt)`
 * upsert on [com.marketdump.storage.table.ModelPerformanceTable].
 */
internal class SelfCalibrationWorker(
    private val config: AppConfig,
    private val outcomeRepo: DecisionOutcomeRepository,
    private val decisionRepo: DecisionRepository,
    private val analysisResultRepo: AnalysisResultRepository,
    private val modelPerformanceRepo: ModelPerformanceRepository,
    private val signalCalibrationRepo: SignalCalibrationRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val telemetry: TelemetryEventLogger? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    fun start() {
        if (!config.selfCalibrationEnabled) {
            logger.info { "Self-calibration worker disabled" }
            return
        }
        logger.info {
            "Self-calibration worker started (daily UTC; windowDays=${config.calibrationWindowDays}, " +
                "minSamples=${config.minOutcomesForSelfTeaching}, cutoff=${config.calibrationDecisionsAfter})"
        }
        // Loop 20: supervised boundary — daily delay-to-UTC-midnight scheduling preserved.
        launchMonitoredJob(scope, HealthWorkerNames.SELF_CALIBRATION, heartbeat, telemetry) {
            while (isActive) {
                val now = Clock.System.now()
                val next = nextUtcMidnightAfter(now)
                delay(next - now)
                cycleMutex.withLock { runCycleSafe() }
            }
        }
    }

    fun stop() {
        scope.cancel()
        logger.info { "Self-calibration worker stopped" }
    }

    internal suspend fun runCycleSafe(asOf: Instant = currentUtcMidnight()) {
        heartbeat?.recordAttempt(HealthWorkerNames.SELF_CALIBRATION)
        runSuspendCatching {
            LoggingContext.withContext(LoggingContext.WORKER to HealthWorkerNames.SELF_CALIBRATION) {
                runCycle(asOf)
            }
        }.onSuccess {
            heartbeat?.recordSuccess(HealthWorkerNames.SELF_CALIBRATION)
        }.onFailure { e ->
            heartbeat?.recordFailure(HealthWorkerNames.SELF_CALIBRATION, e)
            logger.error(e) { "Self-calibration cycle failed at asOf=$asOf" }
        }
    }

    private suspend fun runCycle(asOf: Instant) {
        val windowStart = asOf - config.calibrationWindowDays.days
        val outcomes = outcomeRepo.findEligibleForCalibration(
            windowStart = windowStart,
            windowEnd = asOf,
            cutoff = config.calibrationDecisionsAfter,
        )
        if (outcomes.isEmpty()) {
            logger.info { "Self-calibration: no eligible outcomes in [$windowStart, $asOf) — no writes" }
            return
        }

        // Per-model accumulators (hit-rate denominator excludes flats; sampleCount + pnl include them).
        data class ModelAcc(
            var correctCount: Int = 0,
            var hitRateSampleCount: Int = 0,
            var sampleCount: Int = 0,
            var pnlSum: Double = 0.0,
            var provider: String = "",
        )
        val modelAcc = mutableMapOf<String, ModelAcc>()

        // Per-signal-type accumulators — keyed by durable TradingSignal.signalType, NOT
        // DecisionOutcome.signalTypes (which is populated from per-instance
        // triggeringSignalIds by OutcomeReconciliationWorker).
        data class SignalAcc(
            var correct: Int = 0,
            var total: Int = 0,
        )
        val signalAcc = mutableMapOf<String, SignalAcc>()
        var trendOutcomesSkipped = 0

        for (outcome in outcomes) {
            val decision = decisionRepo.findById(outcome.decisionId) ?: continue
            // Position side drives the realized market direction (closedPnl is position-signed),
            // so it must be threaded into classifyOutcomeDirection — see that function.
            val (cycleId, side) = when (decision) {
                is TradingDecision.OpenLong -> decision.sourceCycleId to SignalDirection.LONG
                is TradingDecision.OpenShort -> decision.sourceCycleId to SignalDirection.SHORT
                else -> null to null
            }
            if (cycleId == null || side == null) continue

            // v2: calibration measures COMMITTEE provider votes only. Trend-sourced decisions
            // carry no votes to calibrate — skip them EXPLICITLY and count the skip (silently
            // finding empty analyses would hide the cohort split). Backward-compat contract:
            // a missing stamp is a committee decision (all historical rows).
            val sourceStamp = when (decision) {
                is TradingDecision.OpenLong -> decision.directionSource
                is TradingDecision.OpenShort -> decision.directionSource
                else -> null
            }
            if (sourceStamp == DirectionSourceKind.TREND) {
                trendOutcomesSkipped++
                continue
            }

            val analyses = analysisResultRepo.findByCycleId(cycleId)
            if (analyses.isEmpty()) continue

            val outcomeDir = classifyOutcomeDirection(side, outcome)

            for (analysis in analyses) {
                val modelVote = ProviderVoteResolver.resolveVote(analysis, decision.symbol) ?: continue
                val acc = modelAcc.getOrPut(analysis.modelId) { ModelAcc(provider = analysis.provider) }
                acc.sampleCount++
                acc.pnlSum += outcome.pnlPercent
                if (outcomeDir != null) {
                    acc.hitRateSampleCount++
                    if (modelVote == outcomeDir) acc.correctCount++
                }

                if (outcomeDir != null) {
                    for (signal in analysis.signals) {
                        if (signal.symbol != decision.symbol) continue
                        val signalType = signal.signalType ?: continue
                        val s = signalAcc.getOrPut(signalType) { SignalAcc() }
                        s.total++
                        if (signal.direction == outcomeDir) s.correct++
                    }
                }
            }
        }

        val priorSnapshots = modelPerformanceRepo.findLatestAll().associateBy { it.modelId }

        for ((modelId, acc) in modelAcc) {
            // No directional evidence → treat as neutral (50% hit) rather than 0%. Keeps
            // a model whose only settled trades were flats near trustWeight = 1.0 instead
            // of punishing it as if it had been directionally wrong.
            val hitRate = if (acc.hitRateSampleCount > 0) {
                acc.correctCount.toDouble() / acc.hitRateSampleCount
            } else {
                0.5
            }
            val avgPnl = if (acc.sampleCount > 0) acc.pnlSum / acc.sampleCount else 0.0
            val target = targetTrustWeight(hitRate, avgPnl, acc.sampleCount)
            val prior = priorSnapshots[modelId]?.trustWeight ?: 1.0
            val clamped = applyPerRunClamp(target, prior)

            modelPerformanceRepo.save(
                ModelPerformanceSnapshot(
                    modelId = modelId,
                    provider = acc.provider,
                    hitRate = hitRate,
                    averagePnlPercent = avgPnl,
                    measuredAt = asOf,
                    trustWeight = clamped,
                    sampleCount = acc.sampleCount,
                ),
            )
        }

        var signalsWritten = 0
        val maxDriftFrac = config.maxCalibrationDriftPercent / 100.0
        for ((signalType, sAcc) in signalAcc) {
            if (sAcc.total == 0) continue
            val prior = signalCalibrationRepo.findBySignalType(signalType) ?: continue
            val empiricalHitRate = sAcc.correct.toDouble() / sAcc.total
            val sampleFactor = sampleFactor(sAcc.total)
            val target = prior.baseConfidence + sampleFactor * (empiricalHitRate - 0.5) * maxDriftFrac
            val perRunClamped = clampBy(target, prior.adjustedConfidence, config.maxCalibrationAdjustmentPerCycle)
            val driftClamped = clampBy(perRunClamped, prior.baseConfidence, maxDriftFrac)
            val finalAdjusted = driftClamped.coerceIn(0.0, 1.0)

            signalCalibrationRepo.save(
                SignalCalibrationEntry(
                    signalType = signalType,
                    baseConfidence = prior.baseConfidence,
                    adjustedConfidence = finalAdjusted,
                    hitRate = empiricalHitRate,
                    sampleCount = sAcc.total,
                    lastUpdatedAt = asOf,
                ),
            )
            signalsWritten++
        }

        logger.info {
            "Self-calibration asOf=$asOf: outcomes=${outcomes.size}, " +
                "modelsUpdated=${modelAcc.size}, signalsUpdated=$signalsWritten " +
                "(signalTypes seen=${signalAcc.size}, trendOutcomesSkipped=$trendOutcomesSkipped)"
        }
        telemetry?.event(
            eventType = EventType.CALIBRATION_SNAPSHOT_WRITTEN,
            severity = Severity.INFO,
            message = "Self-calibration snapshot written",
            attrs = mapOf(
                "asOf" to asOf.toString(),
                "outcomesCount" to outcomes.size.toString(),
                "modelsUpdated" to modelAcc.size.toString(),
                "signalsUpdated" to signalsWritten.toString(),
                "signalTypesSeen" to signalAcc.size.toString(),
                "trendOutcomesSkipped" to trendOutcomesSkipped.toString(),
            ),
        )
    }

    // --- Math helpers (ADR-001 §11.5.2) ---

    private fun targetTrustWeight(hitRate: Double, avgPnlPct: Double, sampleCount: Int): Double {
        val sampleFactor = sampleFactor(sampleCount)
        val hitComponent = 2.0 * (hitRate - 0.5)
        val pnlComponent = (avgPnlPct / PNL_SATURATION_PCT).coerceIn(-1.0, 1.0)
        val rawDelta = HIT_COMPONENT_WEIGHT * hitComponent + PNL_COMPONENT_WEIGHT * pnlComponent
        val maxDriftFrac = config.maxCalibrationDriftPercent / 100.0
        return (1.0 + sampleFactor * rawDelta * maxDriftFrac)
            .coerceIn(1.0 - maxDriftFrac, 1.0 + maxDriftFrac)
    }

    private fun applyPerRunClamp(target: Double, prior: Double): Double {
        val step = config.maxCalibrationAdjustmentPerCycle
        return clampBy(target, prior, step)
    }

    private fun clampBy(x: Double, center: Double, limit: Double): Double =
        x.coerceIn(center - limit, center + limit)

    private fun sampleFactor(sampleCount: Int): Double =
        min(1.0, sampleCount.toDouble() / config.minOutcomesForSelfTeaching.coerceAtLeast(1))

    // Realized market direction implied by a closed trade. closedPnl is POSITION-signed
    // (pnl>0 ⟺ the trade's side was right), so the market went the trade's way on a win and
    // the opposite way on a loss. Deriving direction from the pnl SIGN alone (the old bug)
    // inverted every SHORT — a short wins when price FALLS — corrupting the short-heavy
    // hit-rate. Flats within ±epsilon stay unclassified (excluded from hit-rate).
    private fun classifyOutcomeDirection(side: SignalDirection, o: DecisionOutcome): SignalDirection? = when {
        o.pnlPercent > HIT_RATE_FLAT_EPSILON_PCT -> side
        o.pnlPercent < -HIT_RATE_FLAT_EPSILON_PCT -> side.opposite()
        else -> null
    }

    // --- Time helpers ---

    private fun currentUtcMidnight(): Instant {
        val now = Clock.System.now()
        return now.toLocalDateTime(TimeZone.UTC).date.atStartOfDayIn(TimeZone.UTC)
    }

    private fun nextUtcMidnightAfter(instant: Instant): Instant {
        val tz = TimeZone.UTC
        val today = instant.toLocalDateTime(tz).date
        val tomorrow = today.plus(1, DateTimeUnit.DAY)
        return tomorrow.atStartOfDayIn(tz)
    }
}
