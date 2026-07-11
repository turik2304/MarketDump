package com.marketdump.core.model

import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * Real or simulated outcome of a trading decision.
 *
 * [closedAt] is the exchange close time — bucket timestamp for rolling-window
 * daily/weekly loss triggers. [portfolioEquityAtClose] lets the risk manager
 * normalize [pnlAbsolute] into portfolio-percent loss (ADR-001 §9.3 halts are
 * portfolio-based, not trade-return-based).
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
    val closedAt: Instant,
    val portfolioEquityAtClose: Double,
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
 *
 * v2 additions (all nullable/backfilled — historical rows read back unchanged, and their
 * absent stamps mean COMMITTEE direction + MARKET execution by contract):
 * [cycleId] finally links a rejection to its analysis cycle (kills the replay harness's
 * ±10m heuristic matching); [directionSource]/[executionMode] segment restraint analytics
 * by engine cohort; [directionStrength] carries the source-native conviction (trend |slope|)
 * WITHOUT disguising it as an AI confidence — [signalConfidence] stays committee-semantics
 * and is null on trend-sourced rows.
 */
@Serializable
data class NonActionRecord(
    val id: String,
    val timestamp: Instant,
    val symbol: String,
    val consideredDirection: SignalDirection,
    val rejectionReason: String,
    val signalConfidence: Double? = null,
    val hypotheticalEntryPrice: Double,
    val hypotheticalOutcomePercent: Double? = null,
    val reviewedAt: Instant? = null,
    val cycleId: String? = null,
    val directionSource: DirectionSourceKind? = null,
    val executionMode: ExecutionMode? = null,
    val directionStrength: Double? = null,
)
