package com.marketdump.core.api

import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.model.AiCallStatus
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.core.model.telemetry.TelemetryEvent
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Persistence boundary for raw market events.
 */
interface MarketEventRepository {
    suspend fun save(event: MarketEvent)
    suspend fun saveAll(events: List<MarketEvent>)
    suspend fun findRecent(symbol: String? = null, limit: Int = 100): List<MarketEvent>

    /**
     * Most recent [limit] events of [eventType] for [symbol], DESC by timestamp.
     * Uses the same symbol / news-symbol matching as [findRecent] but filters by
     * stored `event_type`, so the analysis builder can pull curated per-type
     * windows (latest price, recent derivatives/liquidations/on-chain) instead of
     * one flat tick dump in which sparse candles get displaced.
     */
    suspend fun findRecentByType(
        symbol: String,
        eventType: MarketEventType,
        limit: Int = 100,
    ): List<MarketEvent>

    suspend fun findBetween(
        symbol: String,
        from: Instant,
        to: Instant,
        limit: Int = 5000,
    ): List<MarketEvent>
}

/**
 * Persistence boundary for analysis results.
 */
interface AnalysisResultRepository {
    suspend fun save(result: AnalysisResult)
    suspend fun findRecent(symbol: String? = null, limit: Int = 50): List<AnalysisResult>

    /**
     * Return all results stamped with [cycleId]. Phase 3a calibration joins
     * `DecisionOutcome → Decision.sourceCycleId → AnalysisResult[]` by this key.
     */
    suspend fun findByCycleId(cycleId: String): List<AnalysisResult>
}

/**
 * Persistence boundary for trading decisions.
 */
interface DecisionRepository {
    suspend fun save(decision: TradingDecision)
    suspend fun findById(id: String): TradingDecision?
    suspend fun findOpen(limit: Int = 100): List<TradingDecision>
    suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision?
    suspend fun markClosed(decisionId: String)
    suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision?

    /**
     * Earliest timestamp of a same-[symbol] OPEN-type (OpenLong/OpenShort) decision strictly after [after] that
     * is currently open OR already has a [DecisionOutcome] ("outcome-proven"). Exclusive upper bound for
     * closed-pnl attribution (C.P1 / Task #75): a new one-way position opens only after the prior closed, and a
     * phantom no-fill OPEN_* row (closed, outcome-less) must NOT bound. Null when none exists.
     */
    suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant?
}

/**
 * Persistence boundary for trade outcomes.
 */
interface DecisionOutcomeRepository {
    suspend fun save(outcome: DecisionOutcome)
    suspend fun findByDecisionId(decisionId: String): DecisionOutcome?
    suspend fun findSince(since: Instant): List<DecisionOutcome>

    /**
     * Return outcomes in `[windowStart, windowEnd)` with `closedAt >= cutoff`
     * (when provided) and `tradingMode ∈ {PAPER, LIVE}`. Exclusive upper bound
     * supports byte-identical reruns of [com.marketdump.app.SelfCalibrationWorker]
     * for a fixed `asOf = windowEnd` (ADR-001 §11.5.1).
     */
    suspend fun findEligibleForCalibration(
        windowStart: Instant,
        windowEnd: Instant,
        cutoff: Instant?,
    ): List<DecisionOutcome>
}

/**
 * Persistence boundary for vector embeddings with lifecycle support (ADR-001 §11.5).
 */
interface EmbeddingRepository {
    suspend fun upsert(record: EmbeddingRecord)

    suspend fun findSimilar(
        vector: FloatArray,
        namespace: String? = null,
        metadata: Map<String, String> = emptyMap(),
        limit: Int = 5,
    ): List<EmbeddingRecord>

    suspend fun findSimilarWeighted(
        vector: FloatArray,
        namespace: String? = null,
        metadata: Map<String, String> = emptyMap(),
        limit: Int = 5,
    ): List<EmbeddingRecord> = findSimilar(vector, namespace, metadata, limit)

    suspend fun prune(minQualityScore: Double, maxAge: Duration): Int = 0
}

/**
 * Persistence boundary for per-model performance tracking (ADR-001 §11.5).
 */
interface ModelPerformanceRepository {
    /** Upsert by `(modelId, measuredAt)` — idempotent on re-run for a fixed `asOf` bucket. */
    suspend fun save(snapshot: ModelPerformanceSnapshot)
    suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot>

    /**
     * Latest snapshot per distinct `modelId`. Consumed by
     * [com.marketdump.strategy.DecisionEngineImpl] to weight consensus votes.
     */
    suspend fun findLatestAll(): List<ModelPerformanceSnapshot>
}

/**
 * Persistence boundary for signal calibration data (ADR-001 §11.5, ADR-002 §10.2).
 */
interface SignalCalibrationRepository {
    suspend fun save(entry: SignalCalibrationEntry)
    suspend fun findBySignalType(signalType: String): SignalCalibrationEntry?
    suspend fun findAll(): List<SignalCalibrationEntry>
}

/**
 * Persistence boundary for fallback-state durability (Phase 3b-ops).
 *
 * Fallbacks used to live only in-memory. DB-backed persistence lets a
 * `TRADING_HALTED` (or any other) state survive a restart so a process
 * bounce doesn't silently clear a live halt.
 */
interface FallbackStateRepository {
    /** Upsert by [FallbackState.trigger] primary key. */
    suspend fun upsert(state: FallbackState)

    suspend fun delete(trigger: FallbackTrigger)

    /**
     * Rows whose `expiresAt IS NULL OR expiresAt > now`. Expired rows are
     * filtered server-side, not mutated. Callers run [deleteExpired] if
     * they want to keep the table tidy.
     */
    suspend fun findAllActive(now: Instant): List<FallbackState>

    /** Delete rows with `expiresAt <= now`. Returns rows removed (for logging). */
    suspend fun deleteExpired(now: Instant): Int
}

/**
 * Persistence boundary for non-action records (ADR-001 §8.3).
 */
interface NonActionRepository {
    suspend fun save(record: NonActionRecord)
    suspend fun findRecent(limit: Int = 50): List<NonActionRecord>

    /**
     * Oldest-first batch of non-actions awaiting counterfactual scoring (B.P0′): rows whose
     * [NonActionRecord.reviewedAt] is still null and whose [NonActionRecord.timestamp] lies in
     * `[notOlderThan, maturedBefore)` — mature enough that the forward evaluation window has fully
     * closed ([maturedBefore] = now − horizon) yet not older than the backlog reach
     * ([notOlderThan] = now − maxAge). Inclusive lower / exclusive upper bound, ASC, capped at [limit].
     */
    suspend fun findUnscored(maturedBefore: Instant, notOlderThan: Instant, limit: Int): List<NonActionRecord>

    /** Backfill the counterfactual return [hypotheticalOutcomePercent] and stamp [reviewedAt] (row scored). */
    suspend fun updateOutcome(id: String, hypotheticalOutcomePercent: Double, reviewedAt: Instant)

    /** Stamp [reviewedAt] only, leaving the outcome null — a terminally-unscoreable row (won't be retried). */
    suspend fun markReviewed(id: String, reviewedAt: Instant)
}

/**
 * Persistence boundary for the v2 direction-evaluation journal — the source-neutral,
 * every-cycle record of what each direction source resolved (including no-direction reads).
 * Replaces `analysis_results` as the long-term replay candidate source once the committee
 * stops being called on the trade path.
 */
interface DirectionEvaluationRepository {
    suspend fun save(record: com.marketdump.core.model.DirectionEvaluationRecord)
    suspend fun findRecent(limit: Int = 50): List<com.marketdump.core.model.DirectionEvaluationRecord>
}

/**
 * Persistence boundary for AI provider call audits (ADR-001 §7.4).
 *
 * Backs the daily spend cap (restart-safe via DB query at cycle start) and
 * forensic replay of provider prompts + responses.
 */
interface AiCallAuditRepository {
    suspend fun save(audit: AiCallAudit)

    /**
     * Total billed cost since [since], summing rows with positive cost regardless of status.
     * Vendors bill for MALFORMED_RESPONSE calls (tokens consumed), so status-based filtering
     * would undercount. Filter on `costUsd > 0` matches the honest definition of "spent money".
     */
    suspend fun totalCostSince(since: Instant): Double

    suspend fun findRecent(provider: String? = null, limit: Int = 50): List<AiCallAudit>
}

/**
 * Persistence boundary for structured telemetry events (Phase 3c-telemetry).
 *
 * Scope rule: high-signal events only (worker lifecycle, errors, fallbacks,
 * trade execution outcomes). Per-decision facts already live in dedicated
 * tables; verbose DEBUG stays in log files only. Hot-loop events are
 * aggregated into one row per N flushes with [TelemetryEvent.sampleRate] = N.
 *
 * The Phase 3d watchdog reads this table to summarize the last 24h of
 * runtime behavior. Anti-loop note: watchdog's own rows are filtered out
 * via `worker_name != 'watchdog'`.
 */
interface TelemetryEventRepository {
    suspend fun save(event: TelemetryEvent)

    suspend fun findRecent(
        since: Instant,
        severity: Severity? = null,
        worker: String? = null,
        eventType: String? = null,
        limit: Int = 1000,
    ): List<TelemetryEvent>

    /**
     * Tiered retention sweep. When [severityAtMost] is non-null, only rows
     * with `severity <= severityAtMost` (ordinal) are eligible — lets the
     * caller delete INFO at 30d but keep WARN/ERROR until 90d.
     *
     * Returns the number of rows deleted.
     */
    suspend fun deleteOlderThan(cutoff: Instant, severityAtMost: Severity? = null): Int
}

/**
 * Vendor-neutral failure from an AI provider call.
 *
 * [AiAnalysisProvider.analyzeMarketData] returns non-nullable `AnalysisResult`, so real
 * providers must throw on failure. `AnalysisCycleWorker.runProvider` catches and converts
 * to `null`; the 2/3 consensus gate handles the degraded case.
 */
class AiProviderCallException(
    val provider: String,
    val status: AiCallStatus,
    cause: Throwable? = null,
    message: String? = null,
) : RuntimeException(message ?: "$provider call failed with status $status", cause)

// --- Data records ---

/**
 * Stored embedding with lifecycle metadata.
 */
data class EmbeddingRecord(
    val key: String,
    val namespace: String,
    val text: String,
    val vector: FloatArray,
    val metadata: Map<String, String> = emptyMap(),
    val createdAt: Instant,
    val qualityScore: Double = 0.0,
    val decayFactor: Double = 1.0,
    val lastAccessedAt: Instant? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddingRecord) return false
        return key == other.key && namespace == other.namespace &&
            text == other.text && vector.contentEquals(other.vector) &&
            metadata == other.metadata && createdAt == other.createdAt &&
            qualityScore == other.qualityScore && decayFactor == other.decayFactor &&
            lastAccessedAt == other.lastAccessedAt
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + namespace.hashCode()
        result = 31 * result + vector.contentHashCode()
        return result
    }
}

/**
 * Historical performance measurement for one model/provider.
 */
data class ModelPerformanceSnapshot(
    val modelId: String,
    val provider: String,
    val hitRate: Double,
    val averagePnlPercent: Double,
    val sharpeRatio: Double? = null,
    val maxDrawdownPercent: Double? = null,
    val measuredAt: Instant,
    val trustWeight: Double = 1.0,
    val sampleCount: Int = 0,
)

/**
 * Per-rule calibration state (ADR-001 §11.5, ADR-002 §10.2).
 */
data class SignalCalibrationEntry(
    val signalType: String,
    val baseConfidence: Double,
    val adjustedConfidence: Double,
    val hitRate: Double,
    val sampleCount: Int,
    val lastUpdatedAt: Instant,
)
