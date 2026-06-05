package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.time.Instant

/**
 * Normalized output produced by an AI analysis provider.
 */
@Serializable
data class AnalysisResult(
    val analysisId: String,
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
    val retrievedContextRefs: List<String> = emptyList(),
    val modelWeight: Double = 1.0,
    val cycleId: String? = null,
    // The analyzed symbol, stamped by AnalysisCycleWorker. Independent of [signals] so that
    // analysis_results retains symbol attribution even when the provider returns no signals.
    val symbol: String? = null,
    // Parse-hygiene diagnostics: set when AiResponseParser had to strip surrounding non-JSON
    // (e.g. a stray trailing brace) from this provider's raw response. @Transient so they ride
    // along in-memory to AnalysisCycleWorker telemetry but are never serialized or persisted.
    @Transient val responseRepaired: Boolean = false,
    @Transient val responseDroppedChars: Int = 0,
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
    val signalType: String? = null,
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
    val retrievedExperiences: List<String> = emptyList(),
    val autonomyPhase: OperatingPhase? = null,
    val activeFallbacks: List<FallbackState> = emptyList(),
    val currentRegime: MarketRegime = MarketRegime.UNKNOWN,
    val cycleId: String? = null,
    // On-demand market snapshot (multi-timeframe candles + local structure + curated
    // per-type windows) assembled by AnalysisContextBuilder at analysis time. Additive
    // and defaulted so existing constructors/tests still compile.
    val marketSnapshot: AnalysisMarketSnapshot? = null,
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
    val blockingRules: List<String> = emptyList(),
    val requiresManualApproval: Boolean = false,
    val fallbackAction: FallbackTrigger? = null,
)
