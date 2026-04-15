package com.marketdump.aicommon

import kotlinx.serialization.Serializable

/**
 * Strict vendor-agnostic schema the model is instructed to produce.
 *
 * Providers parse their raw text response into this shape, then convert to
 * [com.marketdump.core.model.AnalysisResult] downstream. Unknown keys are ignored
 * by the parser so minor model drift doesn't reject a whole response.
 */
@Serializable
data class AiAnalysisOutputJson(
    val marketSentiment: String,
    val confidenceScore: Double,
    val keyInsights: List<String> = emptyList(),
    val signals: List<TradingSignalJson> = emptyList(),
    val reasoning: String,
    val riskFactors: List<String> = emptyList(),
    val timeHorizon: String,
)

@Serializable
data class TradingSignalJson(
    val symbol: String,
    val direction: String,
    val confidence: Double,
    val rationale: String,
    val timeHorizon: String,
    val signalType: String? = null,
)
