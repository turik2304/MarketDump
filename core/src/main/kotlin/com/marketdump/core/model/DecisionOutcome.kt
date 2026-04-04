package com.marketdump.core.model

import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * Real or simulated outcome of a trading decision.
 */
@Serializable
data class DecisionOutcome(
    val decisionId: String,
    val tradingMode: TradingMode,
    val autonomyPhase: OperatingPhase,
    val entryPrice: Double,
    val exitPrice: Double,
    val pnlAbsolute: Double,
    val pnlPercent: Double,
    val duration: Duration,
    val maxDrawdown: Double,
    val maxProfit: Double,
    val exitReason: ExitReason,
    val marketConditions: String,
    val currentRegime: MarketRegime = MarketRegime.UNKNOWN,
    val riskAdjustedScore: Double? = null,
    val benchmarkReturnPercent: Double? = null,
    val slippageBps: Double? = null,
    val feesUsd: Double? = null,
    val signalTypes: List<String> = emptyList(),
    val modelOutcomes: List<ModelOutcomeDetail> = emptyList(),
)

/**
 * Per-model evaluation for a decision outcome (ADR-001 §11.5).
 */
@Serializable
data class ModelOutcomeDetail(
    val modelId: String,
    val predictedDirection: SignalDirection,
    val confidence: Double,
    val wasCorrect: Boolean,
)

/**
 * Record of a trade that was considered but rejected (ADR-001 §8.3).
 */
@Serializable
data class NonActionRecord(
    val id: String,
    val timestamp: Instant,
    val symbol: String,
    val consideredDirection: SignalDirection,
    val rejectionReason: String,
    val signalConfidence: Double,
    val hypotheticalEntryPrice: Double,
    val hypotheticalOutcomePercent: Double? = null,
    val reviewedAt: Instant? = null,
)
