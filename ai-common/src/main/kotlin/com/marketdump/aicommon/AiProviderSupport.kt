package com.marketdump.aicommon

import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.model.AiCallStatus
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradingSignal
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Shared logic reused by every per-vendor provider: hashing, excerpt creation,
 * audit-row assembly, and conversion of [AiAnalysisOutputJson] into the domain
 * [AnalysisResult]. Kept in `:ai-common` so vendor modules stay thin wrappers
 * around their native HTTP client + request/response shape.
 */
object AiProviderSupport {

    private const val PROMPT_EXCERPT_LEN = 500
    private const val RESPONSE_EXCERPT_LEN = 1000

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun excerpt(text: String, maxLen: Int): String =
        if (text.length <= maxLen) text else text.substring(0, maxLen)

    fun excerptPrompt(text: String): String = excerpt(text, PROMPT_EXCERPT_LEN)

    fun excerptResponse(text: String): String = excerpt(text, RESPONSE_EXCERPT_LEN)

    @OptIn(ExperimentalUuidApi::class)
    fun buildAudit(
        cycleId: String,
        provider: String,
        modelId: String,
        symbol: String,
        promptFull: String,
        responseFull: String,
        payload: String,
        inputTokens: Int,
        outputTokens: Int,
        thinkingTokens: Int?,
        costUsd: Double,
        latencyMs: Long,
        status: AiCallStatus,
        errorMessage: String? = null,
        timestamp: Instant = Clock.System.now(),
    ): AiCallAudit = AiCallAudit(
        id = Uuid.random().toString(),
        cycleId = cycleId,
        provider = provider,
        modelId = modelId,
        symbol = symbol,
        promptHash = sha256Hex(promptFull),
        promptExcerpt = excerptPrompt(promptFull),
        responseExcerpt = excerptResponse(responseFull),
        payload = payload,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        thinkingTokens = thinkingTokens,
        costUsd = costUsd,
        latencyMs = latencyMs,
        status = status,
        errorMessage = errorMessage,
        timestamp = timestamp,
    )

    @OptIn(ExperimentalUuidApi::class)
    fun toAnalysisResult(
        output: AiAnalysisOutputJson,
        provider: String,
        modelId: String,
        timestamp: Instant = Clock.System.now(),
    ): AnalysisResult = AnalysisResult(
        analysisId = Uuid.random().toString(),
        provider = provider,
        modelId = modelId,
        timestamp = timestamp,
        marketSentiment = runCatching { Sentiment.valueOf(output.marketSentiment.uppercase()) }
            .getOrDefault(Sentiment.NEUTRAL),
        confidenceScore = output.confidenceScore.coerceIn(0.0, 1.0),
        keyInsights = output.keyInsights,
        signals = output.signals.map { s ->
            TradingSignal(
                symbol = s.symbol,
                direction = runCatching { SignalDirection.valueOf(s.direction.uppercase()) }
                    .getOrDefault(SignalDirection.NEUTRAL),
                confidence = s.confidence.coerceIn(0.0, 1.0),
                rationale = s.rationale,
                timeHorizon = runCatching { TimeHorizon.valueOf(s.timeHorizon.uppercase()) }
                    .getOrDefault(TimeHorizon.MEDIUM),
                signalType = s.signalType,
            )
        },
        reasoning = output.reasoning,
        riskFactors = output.riskFactors,
        timeHorizon = runCatching { TimeHorizon.valueOf(output.timeHorizon.uppercase()) }
            .getOrDefault(TimeHorizon.MEDIUM),
    )
}
