package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection
import kotlin.math.sqrt

/*
 * EVAL-ONLY, harness-local experience memory for RAG Increment 1 (offline replay). Pure, IO-free, fully
 * unit-testable. Retrieves a candidate trade's OWN past similar-market-structure outcomes so the report can
 * measure whether "similar past closed outcomes" carries predictive/calibration signal — BEFORE any live
 * prompt change, paid embedding, or pgvector (those are deferred to later loops; see
 * docs/specs/completed/260609.1910-rag-memory-eval.md).
 *
 * Deliberately NOT the production `core` `KnowledgeRetriever`/`EmbeddingRepository`: the contract stays
 * eval-local in increment 1 (same precedent as [ReplayFixture]'s flat DTOs), to be promoted to `core` only at
 * the live-shadow loop, shaped by what this eval actually needed.
 *
 * Oracle-safety: a memory is visible to a candidate only under a strict DUAL no-lookahead cutoff (see
 * [ExperienceMemoryIndex.query]); the realized outcome of the CURRENT trade is never read here.
 */

/**
 * The structural features used for memory similarity — the subset of [FeatureKey] describing market-structure
 * SHAPE (vote-derived CONSENSUS_SCORE/AVG_CONFIDENCE/AGREEING_PROVIDERS are intentionally excluded; we compare
 * "what did the chart look like", not the providers). Each carries a PRE-REGISTERED FIXED scale (Codex
 * xhigh-reviewed) — NOT z-scored over the fixture, since global normalization would let a candidate "see" the
 * full distribution (a subtle look-ahead). Scaled-L2 over these, not cosine: magnitude matters for these
 * bounded indicators.
 */
enum class MemoryFeature(val key: FeatureKey, val scale: Double) {
    CI_1H(FeatureKey.CI_1H, 20.0),
    CI_4H(FeatureKey.CI_4H, 20.0),
    ER_1H(FeatureKey.ER_1H, 0.25),
    ER_4H(FeatureKey.ER_4H, 0.25),
    VOLATILITY_PCT_4H(FeatureKey.VOLATILITY_PCT_4H, 2.0),
    TREND_SLOPE_PCT_4H(FeatureKey.TREND_SLOPE_PCT_4H, 0.25),
    RANGE_PCT_4H(FeatureKey.RANGE_PCT_4H, 8.0),
    ;

    companion object {
        /** Min features present in BOTH query+neighbor to score similarity; below this ⇒ no memory (never 0-distance). */
        const val MIN_SHARED_FEATURES = 5
        val COUNT = entries.size
    }
}

/**
 * One past TAKEN trade as a memory record: its entry-time structural [features] (for similarity) + the
 * KNOWLEDGE-time bounds + realized outcome (what the memory "remembers"). [closedAtMs] is the exchange close;
 * [createdAtMs] is when the bot's reconciler recorded it (can lag close).
 */
data class ExperienceRecord(
    val decisionId: String,
    val direction: SignalDirection,
    val entryTimeMs: Long,
    val closedAtMs: Long,
    val createdAtMs: Long,
    val features: ReplayFeatureSet,
    val realizedR: Double,
    val pnlPercent: Double,
    val exitReason: String,
)

/** The query = the CURRENT candidate's entry context (never its outcome). */
data class ExperienceQuery(
    val decisionId: String,
    val direction: SignalDirection,
    val entryTimeMs: Long,
    val features: ReplayFeatureSet,
    val topK: Int = DEFAULT_TOP_K,
) {
    companion object {
        const val DEFAULT_TOP_K = 5
    }
}

/** A retrieved neighbor + its similarity to the query in [0,1] (1 = identical structure). */
data class RetrievedExperience(val record: ExperienceRecord, val similarity: Double)

/**
 * AGGREGATE summary of the retrieved neighbors (aggregate-first by design — at N=31 raw nearest-neighbors are
 * unstable, and rendering raw past examples would also leak past model reasoning). Direction is implicit:
 * neighbors are always same-direction as the query.
 */
data class ExperienceAggregate(
    val neighborCount: Int,
    val avgR: Double,
    val winRate: Double,
    val worstR: Double,
    val avgSimilarity: Double,
) {
    companion object {
        fun of(neighbors: List<RetrievedExperience>): ExperienceAggregate? {
            if (neighbors.isEmpty()) return null
            val rs = neighbors.map { it.record.realizedR }
            return ExperienceAggregate(
                neighborCount = neighbors.size,
                avgR = rs.average(),
                winRate = neighbors.count { it.record.pnlPercent > 0.0 }.toDouble() / neighbors.size,
                worstR = rs.min(),
                avgSimilarity = neighbors.map { it.similarity }.average(),
            )
        }
    }
}

/**
 * Result of a memory lookup for one query: the topK [neighbors] + their [aggregate] + WHY records were
 * excluded (coverage diagnostics, surfaced in the report so the N=31 sparsity is loud, not hidden).
 */
data class MemoryLookup(
    val query: ExperienceQuery,
    val neighbors: List<RetrievedExperience>,
    val aggregate: ExperienceAggregate?,
    val eligibleCount: Int,            // passed dual cutoff + same-direction + self-exclusion + feature floor
    val excludedByFutureClose: Int,    // neighbor.closedAtMs >= entry (outcome not closed yet)
    val excludedByFutureCreated: Int,  // closed in time but createdAtMs >= entry (not yet known to the bot)
    val excludedTooFewFeatures: Int,   // < MIN_SHARED_FEATURES shared ⇒ not scoreable
)

/**
 * Pure memory index over the fixture's TAKEN trades. Built ONCE from all records; each [query] applies the
 * per-query no-lookahead filter (NOT insertion/entry order — a prior-ENTRY trade whose outcome closes/was
 * recorded AFTER the candidate must be invisible). Similarity = scaled-L2 over [MemoryFeature]:
 * `distance = sqrt(mean(((qv - rv)/scale)^2))` over SHARED present features (≥ MIN_SHARED_FEATURES required);
 * `similarity = 1 / (1 + distance)`.
 */
class ExperienceMemoryIndex(private val records: List<ExperienceRecord>) {

    fun query(q: ExperienceQuery): MemoryLookup {
        var excludedByFutureClose = 0
        var excludedByFutureCreated = 0
        var excludedTooFewFeatures = 0
        val scored = ArrayList<RetrievedExperience>(records.size)
        for (rec in records) {
            if (rec.decisionId == q.decisionId) continue       // self-exclusion (also covered by strict time cut)
            if (rec.direction != q.direction) continue         // same-direction neighbors only
            // DUAL knowledge-time cutoff; strict `<`, so equality EXCLUDES (fail-closed on ambiguous ordering).
            if (rec.closedAtMs >= q.entryTimeMs) {
                excludedByFutureClose++
                continue
            }
            if (rec.createdAtMs >= q.entryTimeMs) {
                excludedByFutureCreated++
                continue
            }
            val sim = similarity(q.features, rec.features)
            if (sim == null) {
                excludedTooFewFeatures++
                continue
            }
            scored += RetrievedExperience(rec, sim)
        }
        val neighbors = scored
            .sortedWith(compareByDescending<RetrievedExperience> { it.similarity }.thenBy { it.record.entryTimeMs })
            .take(q.topK)
        return MemoryLookup(
            query = q,
            neighbors = neighbors,
            aggregate = ExperienceAggregate.of(neighbors),
            eligibleCount = scored.size,
            excludedByFutureClose = excludedByFutureClose,
            excludedByFutureCreated = excludedByFutureCreated,
            excludedTooFewFeatures = excludedTooFewFeatures,
        )
    }

    companion object {
        /**
         * Scaled-L2 similarity over features present in BOTH sets; null when fewer than
         * [MemoryFeature.MIN_SHARED_FEATURES] are shared (missing data is NEVER treated as zero distance).
         */
        fun similarity(a: ReplayFeatureSet, b: ReplayFeatureSet): Double? {
            var sumSq = 0.0
            var shared = 0
            for (mf in MemoryFeature.entries) {
                val av = a[mf.key] ?: continue
                val bv = b[mf.key] ?: continue
                val d = (av - bv) / mf.scale
                sumSq += d * d
                shared++
            }
            if (shared < MemoryFeature.MIN_SHARED_FEATURES) return null
            val distance = sqrt(sumSq / shared)
            return 1.0 / (1.0 + distance)
        }
    }
}
