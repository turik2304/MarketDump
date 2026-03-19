package com.marketdump.core.api

import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.TradingDecision
import kotlinx.datetime.Instant

/**
 * Persistence boundary for raw market events.
 */
interface MarketEventRepository {
    suspend fun save(event: MarketEvent)

    suspend fun saveAll(events: List<MarketEvent>)

    suspend fun findRecent(symbol: String? = null, limit: Int = 100): List<MarketEvent>
}

/**
 * Persistence boundary for analysis results.
 */
interface AnalysisResultRepository {
    suspend fun save(result: AnalysisResult)

    suspend fun findRecent(symbol: String? = null, limit: Int = 50): List<AnalysisResult>
}

/**
 * Persistence boundary for trading decisions.
 */
interface DecisionRepository {
    suspend fun save(decision: TradingDecision)

    suspend fun findById(id: String): TradingDecision?

    suspend fun findOpen(limit: Int = 100): List<TradingDecision>
}

/**
 * Persistence boundary for trade outcomes.
 */
interface DecisionOutcomeRepository {
    suspend fun save(outcome: DecisionOutcome)

    suspend fun findByDecisionId(decisionId: String): DecisionOutcome?
}

/**
 * Persistence boundary for vector embeddings.
 */
interface EmbeddingRepository {
    suspend fun upsert(record: EmbeddingRecord)

    suspend fun findSimilar(vector: FloatArray, limit: Int = 5): List<EmbeddingRecord>
}

/**
 * Persistence boundary for per-model performance tracking.
 */
interface ModelPerformanceRepository {
    suspend fun save(snapshot: ModelPerformanceSnapshot)

    suspend fun findRecent(modelId: String, since: Instant): List<ModelPerformanceSnapshot>
}

/**
 * Stored embedding and its original text payload.
 */
data class EmbeddingRecord(
    val key: String,
    val text: String,
    val vector: FloatArray,
    val createdAt: Instant,
)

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
)
