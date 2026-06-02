package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Decision produced by the strategy layer.
 *
 * Variants:
 * - `OpenLong`: open a long position
 * - `OpenShort`: open a short position
 * - `CloseLong`: close an existing long
 * - `CloseShort`: close an existing short
 * - `Hold`: take no immediate action and review later
 */
@Serializable
sealed interface TradingDecision {
    val id: String
    val timestamp: Instant
    val symbol: String
    val rationale: String
    val consensusScore: Double
    val riskScore: Double
    val triggeringSignalIds: List<String>
    val autonomyPhase: OperatingPhase
    val tradingMode: TradingMode

    @Serializable
    data class OpenLong(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        override val triggeringSignalIds: List<String> = emptyList(),
        override val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        override val tradingMode: TradingMode = TradingMode.PAPER,
        val entryPrice: Double,
        val targetPrice: Double,
        val stopLossPrice: Double,
        val positionSizePercent: Double,
        val timeHorizon: TimeHorizon,
        val sourceCycleId: String? = null,
    ) : TradingDecision

    @Serializable
    data class OpenShort(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        override val triggeringSignalIds: List<String> = emptyList(),
        override val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        override val tradingMode: TradingMode = TradingMode.PAPER,
        val entryPrice: Double,
        val targetPrice: Double,
        val stopLossPrice: Double,
        val positionSizePercent: Double,
        val timeHorizon: TimeHorizon,
        val sourceCycleId: String? = null,
    ) : TradingDecision

    @Serializable
    data class CloseLong(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        override val triggeringSignalIds: List<String> = emptyList(),
        override val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        override val tradingMode: TradingMode = TradingMode.PAPER,
        val exitPrice: Double,
        val originalDecisionId: String,
        val positionId: String,
    ) : TradingDecision

    @Serializable
    data class CloseShort(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        override val triggeringSignalIds: List<String> = emptyList(),
        override val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        override val tradingMode: TradingMode = TradingMode.PAPER,
        val exitPrice: Double,
        val originalDecisionId: String,
        val positionId: String,
    ) : TradingDecision

    @Serializable
    data class Hold(
        override val id: String,
        override val timestamp: Instant,
        override val symbol: String,
        override val rationale: String,
        override val consensusScore: Double,
        override val riskScore: Double,
        override val triggeringSignalIds: List<String> = emptyList(),
        override val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
        override val tradingMode: TradingMode = TradingMode.PAPER,
        val reviewAt: Instant,
    ) : TradingDecision
}

/**
 * Candidate trade before risk validation finalizes it.
 */
@Serializable
data class ProposedDecision(
    val symbol: String,
    val direction: SignalDirection,
    val rationale: String,
    val entryPrice: Double,
    val stopLossPrice: Double,
    val targetPrice: Double? = null,
    val requestedPositionSizePercent: Double,
    val timeHorizon: TimeHorizon,
    val triggeredRules: List<String> = emptyList(),
    val confidenceBasis: Map<String, Double> = emptyMap(),
)

/**
 * Input used by the decision engine to turn analysis into a single trade action.
 */
@Serializable
data class DecisionContext(
    val symbol: String,
    val analysisResults: List<AnalysisResult>,
    val latestEvents: List<MarketEvent>,
    val portfolioBalance: PortfolioBalance,
    val openPositions: List<Position>,
    val retrievedExperiences: List<String> = emptyList(),
    val autonomyPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
    val activeFallbacks: List<FallbackState> = emptyList(),
    val currentRegime: MarketRegime = MarketRegime.UNKNOWN,
    val cycleId: String? = null,
    /** Higher-timeframe candle/structure snapshot (same one fed to the AI); used by ATR exits. Nullable/defaulted. */
    val marketSnapshot: AnalysisMarketSnapshot? = null,
)

/**
 * Position snapshot reported by an exchange or paper-trading executor.
 */
@Serializable
data class Position(
    val symbol: String,
    val side: SignalDirection,
    val size: Double,
    val entryPrice: Double,
    val markPrice: Double? = null,
    val unrealizedPnl: Double? = null,
    val leverage: Double? = null,
    val positionId: String,
    val openedAt: Instant? = null,
)

/**
 * Current portfolio state used by strategy and risk components.
 */
@Serializable
data class PortfolioBalance(
    val totalEquityUsd: Double,
    val availableBalanceUsd: Double,
    val unrealizedPnlUsd: Double = 0.0,
    val realizedPnlUsd: Double = 0.0,
)

/**
 * Result returned after attempting to execute a trade or risk-management action.
 */
@Serializable
data class ExecutionResult(
    val status: ExecutionStatus,
    val orderId: String? = null,
    val message: String? = null,
    val executedPrice: Double? = null,
    val executedQuantity: Double? = null,
    val slippageBps: Double? = null,
    val latencyMs: Long? = null,
    val isMaker: Boolean? = null,
    val feesUsd: Double? = null,
)
