package com.marketdump.app

import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradingSignal
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

enum class StubStrategy { TREND_FOLLOWER, CONTRARIAN }

/**
 * Deterministic AI provider stub for pipeline validation.
 *
 * Two instances with different strategies exercise consensus paths:
 * - TREND_FOLLOWER: follows 24h price direction
 * - CONTRARIAN: opposes strong moves (>3%), agrees on moderate moves
 */
internal class StubAiAnalysisProvider(
    override val name: String,
    override val modelId: String,
    private val strategy: StubStrategy,
) : AiAnalysisProvider {

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult {
        val symbol = context.symbol
        val now = Clock.System.now()

        val latestPrice = context.recentEvents
            .filterIsInstance<MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }

        val changePercent = latestPrice?.changePercent24h ?: 0.0

        val (direction, confidence) = when (strategy) {
            StubStrategy.TREND_FOLLOWER -> trendFollower(changePercent)
            StubStrategy.CONTRARIAN -> contrarian(changePercent)
        }

        val sentiment = when (direction) {
            SignalDirection.LONG -> Sentiment.BULLISH
            SignalDirection.SHORT -> Sentiment.BEARISH
            SignalDirection.NEUTRAL -> Sentiment.NEUTRAL
        }

        val signals = if (direction != SignalDirection.NEUTRAL) {
            listOf(
                TradingSignal(
                    symbol = symbol,
                    direction = direction,
                    confidence = confidence,
                    rationale = "${strategy.name}: 24h change ${String.format("%.2f", changePercent)}%",
                    timeHorizon = TimeHorizon.MEDIUM,
                    signalType = "STUB_${strategy.name}",
                ),
            )
        } else emptyList()

        return AnalysisResult(
            analysisId = Uuid.random().toString(),
            provider = name,
            modelId = modelId,
            timestamp = now,
            marketSentiment = sentiment,
            confidenceScore = confidence,
            keyInsights = listOf("Stub analysis: ${strategy.name} on $symbol"),
            signals = signals,
            reasoning = "Stub ${strategy.name} provider — 24h change: ${String.format("%.2f", changePercent)}%",
            riskFactors = emptyList(),
            timeHorizon = TimeHorizon.MEDIUM,
        )
    }

    override suspend fun assessRisk(decision: ProposedDecision): RiskAssessment {
        return RiskAssessment(
            approved = true,
            riskScore = 0.2,
            level = RiskLevel.LOW,
            reasons = listOf("Stub provider — defers to RiskManager"),
        )
    }

    private fun trendFollower(changePercent: Double): Pair<SignalDirection, Double> {
        return when {
            changePercent > 1.0 -> SignalDirection.LONG to (0.55 + (changePercent / 100.0).coerceAtMost(0.20))
            changePercent < -1.0 -> SignalDirection.SHORT to (0.55 + (abs(changePercent) / 100.0).coerceAtMost(0.20))
            else -> SignalDirection.NEUTRAL to 0.40
        }
    }

    private fun contrarian(changePercent: Double): Pair<SignalDirection, Double> {
        return when {
            changePercent > 3.0 -> SignalDirection.SHORT to (0.55 + (changePercent / 100.0).coerceAtMost(0.20))
            changePercent < -3.0 -> SignalDirection.LONG to (0.55 + (abs(changePercent) / 100.0).coerceAtMost(0.20))
            changePercent > 1.0 -> SignalDirection.LONG to (0.55 + (changePercent / 100.0).coerceAtMost(0.15))
            changePercent < -1.0 -> SignalDirection.SHORT to (0.55 + (abs(changePercent) / 100.0).coerceAtMost(0.15))
            else -> SignalDirection.NEUTRAL to 0.40
        }
    }
}
