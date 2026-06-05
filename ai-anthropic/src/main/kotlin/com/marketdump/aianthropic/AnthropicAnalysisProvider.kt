package com.marketdump.aianthropic

import com.marketdump.aianthropic.client.AnthropicClient
import com.marketdump.aianthropic.client.AnthropicMessage
import com.marketdump.aianthropic.client.AnthropicOutputConfig
import com.marketdump.aianthropic.client.AnthropicRequest
import com.marketdump.aianthropic.client.AnthropicResponse
import com.marketdump.aianthropic.client.AnthropicThinking
import com.marketdump.aianthropic.client.extractText
import com.marketdump.aicommon.AiPricingCatalog
import com.marketdump.aicommon.AiPromptBuilder
import com.marketdump.aicommon.AiProviderSupport
import com.marketdump.aicommon.AiResponseParseException
import com.marketdump.aicommon.AiResponseParser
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
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

class AnthropicAnalysisProvider internal constructor(
    override val name: String,
    override val modelId: String,
    private val client: AnthropicClient,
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
        val request = AnthropicRequest(
            model = modelId,
            system = prompt.system,
            messages = listOf(AnthropicMessage(role = "user", content = userContent)),
            maxTokens = config.aiAnthropicMaxTokens,
            thinking = AnthropicThinking(type = "adaptive", display = "summarized"),
            outputConfig = AnthropicOutputConfig(effort = config.aiAnthropicThinkingEffort),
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
                else -> if (httpResponse.status.value !in 200..299) throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.FAILED, "HTTP ${httpResponse.status.value}",
                )
            }

            val parsed: AnthropicResponse = try {
                json.decodeFromString(AnthropicResponse.serializer(), responseBody)
            } catch (e: Exception) {
                throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MALFORMED_RESPONSE, "Envelope parse failed: ${e.message}", e,
                )
            }

            if (parsed.error != null) throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.FAILED, "Anthropic error: ${parsed.error.message}",
            )

            if (parsed.stopReason == "max_tokens") {
                val u = parsed.usage
                val inTok = u?.inputTokens ?: 0
                val outTok = u?.outputTokens ?: 0
                throw failure(
                    cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                    AiCallStatus.MALFORMED_RESPONSE, "Response truncated (stop_reason=max_tokens)",
                    inputTokens = inTok, outputTokens = outTok,
                    costUsd = AiPricingCatalog.computeCost(modelId, inTok, outTok, null),
                )
            }

            rawResponseText = parsed.extractText()
            if (rawResponseText.isBlank()) throw failure(
                cycleId, context.symbol, promptFull, responseBody, requestJson, startedAt,
                AiCallStatus.MALFORMED_RESPONSE, "Empty content",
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
                // Anthropic bundles thinking into output_tokens (usage has no separate count),
                // so it is already priced via the output rate — keep null to avoid double-counting.
                thinkingTokens = null,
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
        val p = buildJsonObject {
            put("promptFull", JsonPrimitive(promptFull))
            put("responseFull", JsonPrimitive(responseFull))
            put("vendorRequest", JsonPrimitive(requestJson))
            put("vendorResponse", JsonPrimitive(rawBody))
        }
        return json.encodeToString(JsonObject.serializer(), p)
    }
}
