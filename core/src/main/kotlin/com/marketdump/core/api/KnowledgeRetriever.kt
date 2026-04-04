package com.marketdump.core.api

import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.TradingDecision
import kotlin.time.Instant

/**
 * Hybrid knowledge retrieval combining structured (SQL) and semantic (vector) queries.
 *
 * This is an orchestration interface over repositories, NOT a persistence boundary.
 * Implementations compose [DecisionRepository], [EmbeddingRepository], and other
 * repositories to provide unified retrieval (ADR-001 §11.2).
 */
interface KnowledgeRetriever {

    /**
     * SQL-based: find past decisions matching specific metric conditions.
     */
    suspend fun findDecisionsByMetricCondition(
        symbol: String,
        metricName: String,
        minValue: Double,
        maxValue: Double,
        limit: Int = 10,
    ): List<TradingDecision>

    /**
     * Vector-based: find semantically similar past analyses.
     */
    suspend fun findSimilarAnalyses(
        queryText: String,
        limit: Int = 5,
    ): List<AnalysisResult>

    /**
     * SQL-based: find decisions where specific signal patterns co-occurred.
     */
    suspend fun findSignalPatterns(
        signalTypes: List<String>,
        since: Instant,
        limit: Int = 10,
    ): List<TradingDecision>

    /**
     * Combined: SQL filter then vector re-rank for regime-aware retrieval.
     */
    suspend fun findSimilarDecisionsInRegime(
        queryText: String,
        symbol: String? = null,
        since: Instant? = null,
        limit: Int = 5,
    ): List<TradingDecision>
}
