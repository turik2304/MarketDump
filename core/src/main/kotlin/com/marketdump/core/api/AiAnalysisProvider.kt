package com.marketdump.core.api

import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment

/**
 * AI provider capable of market analysis and risk review.
 */
interface AiAnalysisProvider {
    val name: String
    val modelId: String

    suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult

    suspend fun assessRisk(decision: ProposedDecision): RiskAssessment
}
