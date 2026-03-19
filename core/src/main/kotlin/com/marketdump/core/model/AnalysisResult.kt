package com.marketdump.core.model

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Normalized output produced by an AI analysis provider.
 */
@Serializable
data class AnalysisResult(
    val provider: String,
    val modelId: String,
    val timestamp: Instant,
    val marketSentiment: Sentiment,
    val confidenceScore: Double,
    val keyInsights: List<String>,
    val signals: List<TradingSignal>,
    val reasoning: String,
    val riskFactors: List<String>,
    val timeHorizon: TimeHorizon,
)

/**
 * A structured trading signal extracted from analysis.
 */
@Serializable
data class TradingSignal(
    val symbol: String,
    val direction: SignalDirection,
    val confidence: Double,
    val rationale: String,
    val timeHorizon: TimeHorizon,
)

/**
 * Full context sent to an AI provider for analysis.
 */
@Serializable
data class AnalysisContext(
    val symbol: String,
    val timestamp: Instant,
    val recentEvents: List<MarketEvent>,
    val openPositions: List<Position> = emptyList(),
    val portfolioBalance: PortfolioBalance? = null,
    val relatedDecisions: List<TradingDecision> = emptyList(),
)

/**
 * Result of validating a possible trade against hard risk rules.
 */
@Serializable
data class RiskAssessment(
    val approved: Boolean,
    val riskScore: Double,
    val level: RiskLevel,
    val reasons: List<String> = emptyList(),
    val recommendedPositionSizePercent: Double? = null,
)
