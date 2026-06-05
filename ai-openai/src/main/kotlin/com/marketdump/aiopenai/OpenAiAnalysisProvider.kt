package com.marketdump.aiopenai

import com.marketdump.aicommon.AiPricingCatalog
import com.marketdump.aicommon.AiPromptBuilder
import com.marketdump.aicommon.AiProviderSupport
import com.marketdump.aicommon.AiResponseParseException
import com.marketdump.aicommon.AiResponseParser
import com.marketdump.aiopenai.client.OpenAiClient
import com.marketdump.aiopenai.client.OpenAiMessage
import com.marketdump.aiopenai.client.OpenAiReasoning
import com.marketdump.aiopenai.client.OpenAiRequest
import com.marketdump.aiopenai.client.OpenAiResponse
import com.marketdump.aiopenai.client.extractText
import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AiProviderCallException
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AiCallStatus
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * OpenAI /v1/responses-backed [AiAnalysisProvider] (Phase 2b).
 *
 * Every call is persisted as an [com.marketdump.core.model.AiCallAudit] row —
 * success or failure — so daily spend tracking is restart-safe and forensic
 * replay is always possible.
 */
class OpenAiAnalysisProvider internal constructor(
    override val name: String,
    override val modelId: String,
    private val client: OpenAiClient,
    private val auditRepo: AiCallAuditRepository,
    private val config: AppConfig,
) : AiAnalysisProvider {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun analyzeMarketData(context: AnalysisContext): AnalysisResult {
        val prompt = AiPromptBuilder.build(context)
        val promptFull = prompt.fullText()
        val cycleId = context.cycleId ?: Uuid.random().toString()

        val userContent = "${prompt.task}\n\nOUTPUT SCHEMA:\n${prompt.outputSchema}"
        val request = OpenAiRequest(
            model = modelId,
            input = listOf(
                OpenAiMessage(role = "system", content = prompt.system),
                OpenAiMessage(role = "user", content = userContent),
            ),
            reasoning = OpenAiReasoning(effort = config.aiOpenAiReasoningEffort),
            maxOutputTokens = config.aiOpenAiMaxOutputTokens,
        )
        val requestJson = json.encodeToString(request)

        val startedAt = Clock.System.now()
        val timeoutMs = config.aiCallTimeoutSeconds * 1000L

        var rawResponseText = ""
        var responseBody = ""

        try {
            val httpResponse = withTimeout(timeoutMs) { client.call(request) }
            responseBody = httpResponse.bodyAsText()
            AiProviderSupport.logVendorResponse(name, modelId, httpResponse.status.value.toString(), responseBody, isError = false)

            when (httpResponse.status) {
                HttpStatusCode.TooManyRequests -> throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.RATE_LIMITED, "HTTP 429 rate limited",
                )
                HttpStatusCode.NotFound -> throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MODEL_NOT_FOUND, "HTTP 404 model not found: $modelId",
                )
                else -> if (!httpResponse.status.isSuccess()) throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.FAILED, "HTTP ${httpResponse.status.value}",
                )
            }

            val parsed: OpenAiResponse = try {
                json.decodeFromString(OpenAiResponse.serializer(), responseBody)
            } catch (e: Exception) {
                throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MALFORMED_RESPONSE, "Envelope parse failed: ${e.message}", e,
                )
            }

            if (parsed.error != null) throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.FAILED, "OpenAI error: ${parsed.error.message}",
            )

            if (parsed.status == "incomplete" && parsed.incompleteDetails?.reason == "max_output_tokens") {
                val u = parsed.usage
                val inTok = u?.inputTokens ?: 0
                val outTok = u?.outputTokens ?: 0
                throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MALFORMED_RESPONSE, "Response truncated (incomplete: max_output_tokens)",
                    inputTokens = inTok, outputTokens = outTok,
                    costUsd = AiPricingCatalog.computeCost(modelId, inTok, outTok, null),
                )
            }

            rawResponseText = parsed.extractText()
            if (rawResponseText.isBlank()) throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.MALFORMED_RESPONSE, "Empty output text",
            )

            val decodedResponse = try {
                AiResponseParser.parseDetailed(rawResponseText)
            } catch (e: AiResponseParseException) {
                throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MALFORMED_RESPONSE, e.message, e,
                )
            }

            val usage = parsed.usage
            val inputTokens = usage?.inputTokens ?: 0
            val outputTokens = usage?.outputTokens ?: 0
            val reasoningTokens = usage?.outputTokensDetails?.reasoningTokens
            val costUsd = AiPricingCatalog.computeCost(modelId, inputTokens, outputTokens, null)
            val latencyMs = (Clock.System.now() - startedAt).inWholeMilliseconds

            val payload = buildPayload(promptFull, rawResponseText, requestJson, responseBody)
            val audit = AiProviderSupport.buildAudit(
                cycleId = cycleId,
                provider = name,
                modelId = modelId,
                symbol = context.symbol,
                promptFull = promptFull,
                responseFull = rawResponseText,
                payload = payload,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                thinkingTokens = reasoningTokens,
                costUsd = costUsd,
                latencyMs = latencyMs,
                status = AiCallStatus.SUCCESS,
            )
            runCatching { auditRepo.save(audit) }
                .onFailure { logger.warn(it) { "Failed to persist audit for $name/$modelId" } }

            return AiProviderSupport.toAnalysisResult(
                decodedResponse.output,
                provider = name,
                modelId = modelId,
                responseRepaired = decodedResponse.repaired,
                responseDroppedChars = decodedResponse.droppedChars,
            )
        } catch (e: AiProviderCallException) {
            throw e
        } catch (e: TimeoutCancellationException) {
            throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.TIMEOUT, "Call timed out after ${timeoutMs}ms", e,
            )
        } catch (e: HttpRequestTimeoutException) {
            throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.TIMEOUT, "HTTP timeout", e,
            )
        } catch (e: Exception) {
            throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.FAILED, e.message ?: e::class.simpleName ?: "unknown failure", e,
            )
        }
    }

    override suspend fun assessRisk(decision: ProposedDecision): RiskAssessment =
        RiskAssessment(approved = true, riskScore = 0.0, level = RiskLevel.LOW)

    private suspend fun failure(
        cycleId: String,
        symbol: String,
        promptFull: String,
        rawResponse: String,
        requestJson: String,
        startedAt: kotlin.time.Instant,
        status: AiCallStatus,
        errorMessage: String?,
        cause: Throwable? = null,
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        costUsd: Double = 0.0,
    ): AiProviderCallException {
        if (rawResponse.isNotBlank()) {
            AiProviderSupport.logVendorResponse(name, modelId, status.name, rawResponse, isError = true)
        }
        val latencyMs = (Clock.System.now() - startedAt).inWholeMilliseconds
        val payload = buildPayload(promptFull, rawResponse, requestJson, rawResponse)
        val audit = AiProviderSupport.buildAudit(
            cycleId = cycleId,
            provider = name,
            modelId = modelId,
            symbol = symbol,
            promptFull = promptFull,
            responseFull = rawResponse,
            payload = payload,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            thinkingTokens = null,
            costUsd = costUsd,
            latencyMs = latencyMs,
            status = status,
            errorMessage = errorMessage,
        )
        runCatching { auditRepo.save(audit) }
            .onFailure { logger.warn(it) { "Failed to persist failure audit for $name/$modelId" } }
        return AiProviderCallException(provider = name, status = status, cause = cause, message = errorMessage)
    }

    private fun buildPayload(
        promptFull: String,
        responseFull: String,
        requestJson: String,
        rawBody: String,
    ): String {
        val p = kotlinx.serialization.json.buildJsonObject {
            put("promptFull", kotlinx.serialization.json.JsonPrimitive(promptFull))
            put("responseFull", kotlinx.serialization.json.JsonPrimitive(responseFull))
            put("vendorRequest", kotlinx.serialization.json.JsonPrimitive(requestJson))
            put("vendorResponse", kotlinx.serialization.json.JsonPrimitive(rawBody))
        }
        return json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), p)
    }
}

private fun HttpStatusCode.isSuccess(): Boolean = value in 200..299
