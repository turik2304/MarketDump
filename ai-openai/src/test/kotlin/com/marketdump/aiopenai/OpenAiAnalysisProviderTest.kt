package com.marketdump.aiopenai

import com.marketdump.aiopenai.client.OpenAiClient
import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AiProviderCallException
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AiCallAudit
import com.marketdump.core.model.AiCallStatus
import com.marketdump.core.model.AnalysisContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Instant

class OpenAiAnalysisProviderTest {

    private class CapturingAuditRepo : AiCallAuditRepository {
        val saved = mutableListOf<AiCallAudit>()
        override suspend fun save(audit: AiCallAudit) {
            saved.add(audit)
        }
        override suspend fun totalCostSince(since: Instant): Double = 0.0
        override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = saved
    }

    private fun mockClient(status: HttpStatusCode, body: String): OpenAiClient {
        val engine = MockEngine { _ ->
            respond(
                content = ByteReadChannel(body),
                status = status,
                headers = headersOf("Content-Type", "application/json"),
            )
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return OpenAiClient(http, "test-key")
    }

    private fun context() = AnalysisContext(
        symbol = "BTCUSDT",
        timestamp = Clock.System.now(),
        recentEvents = emptyList(),
        cycleId = "cycle-1",
    )

    private val validOutput = """{
        "marketSentiment": "BULLISH",
        "confidenceScore": 0.7,
        "keyInsights": [],
        "signals": [{"symbol":"BTCUSDT","direction":"LONG","confidence":0.7,"rationale":"trend","timeHorizon":"MEDIUM"}],
        "reasoning": "ok",
        "riskFactors": [],
        "timeHorizon": "MEDIUM"
    }""".trimIndent()

    private fun successBody(): String {
        val escaped = validOutput
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        return """{
            "output": [
              {"type":"message","content":[{"type":"output_text","text":"$escaped"}]}
            ],
            "usage": {
              "input_tokens": 1000,
              "output_tokens": 500,
              "output_tokens_details": {"reasoning_tokens": 100}
            }
        }""".trimIndent()
    }

    private fun provider(client: OpenAiClient, audit: CapturingAuditRepo) = OpenAiAnalysisProvider(
        name = "openai",
        modelId = "gpt-5.5",
        client = client,
        auditRepo = audit,
        config = AppConfig(),
    )

    @Test
    fun `success — returns AnalysisResult + persists SUCCESS audit with cost`() = runBlocking {
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, successBody()), audit).analyzeMarketData(context())

        assertEquals("openai", result.provider)
        assertEquals("gpt-5.5", result.modelId)
        assertEquals(0.7, result.confidenceScore, 1e-9)
        assertEquals(1, audit.saved.size, "audit row must be persisted")
        val row = audit.saved.single()
        assertEquals(AiCallStatus.SUCCESS, row.status)
        assertEquals(1000, row.inputTokens)
        assertEquals(500, row.outputTokens)
        assertEquals(100, row.thinkingTokens, "reasoning_tokens captured in thinkingTokens")
        assertTrue(row.costUsd > 0, "cost must be positive")
        assertEquals("cycle-1", row.cycleId)
    }

    @Test
    fun `rate limit (429) — persists RATE_LIMITED audit and throws`() = runBlocking {
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.TooManyRequests, """{"error":"too many"}"""), audit)
                    .analyzeMarketData(context())
            }
        }
        assertEquals(AiCallStatus.RATE_LIMITED, audit.saved.single().status)
    }

    @Test
    fun `404 — persists MODEL_NOT_FOUND audit and throws`() = runBlocking {
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.NotFound, """{"error":"model not found"}"""), audit)
                    .analyzeMarketData(context())
            }
        }
        assertEquals(AiCallStatus.MODEL_NOT_FOUND, audit.saved.single().status)
    }

    @Test
    fun `malformed response text — persists MALFORMED_RESPONSE audit with raw body`() = runBlocking {
        val malformedBody = """{"output":[{"content":[{"type":"output_text","text":"this is not json"}]}]}"""
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.OK, malformedBody), audit)
                    .analyzeMarketData(context())
            }
        }
        val row = audit.saved.single()
        assertEquals(AiCallStatus.MALFORMED_RESPONSE, row.status)
        assertTrue(row.payload.contains("this is not json"), "raw response captured in payload")
    }

    @Test
    fun `500 — persists FAILED audit and throws`() = runBlocking {
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.InternalServerError, "server error"), audit)
                    .analyzeMarketData(context())
            }
        }
        assertEquals(AiCallStatus.FAILED, audit.saved.single().status)
    }

    private fun capturingClient(captured: StringBuilder, body: String): OpenAiClient {
        val engine = MockEngine { request ->
            captured.append((request.body as TextContent).text)
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf("Content-Type", "application/json"),
            )
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return OpenAiClient(http, "test-key")
    }

    @Test
    fun `request sends reasoning effort and max output tokens`() = runBlocking {
        val captured = StringBuilder()
        provider(capturingClient(captured, successBody()), CapturingAuditRepo()).analyzeMarketData(context())
        val req = captured.toString()
        assertTrue(req.contains("\"effort\":\"high\""), "reasoning.effort must be high: $req")
        assertTrue(req.contains("\"max_output_tokens\":128000"), "max_output_tokens must be 128000: $req")
    }

    @Test
    fun `reasoning item before message — extracts only the assistant message`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        val body = """{
            "output": [
              {"type":"reasoning","summary":[{"type":"summary_text","text":"thinking hard"}]},
              {"type":"message","content":[{"type":"output_text","text":"$escaped"}]}
            ],
            "usage": {"input_tokens":10,"output_tokens":20,"output_tokens_details":{"reasoning_tokens":5}}
        }""".trimIndent()
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context())
        assertEquals(AiCallStatus.SUCCESS, audit.saved.single().status)
        assertEquals(0.7, result.confidenceScore, 1e-9)
    }

    @Test
    fun `incomplete max_output_tokens — MALFORMED but still records billed cost`() = runBlocking {
        val body = """{"output":[{"type":"message","content":[{"type":"output_text","text":"partial"}]}],"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":1000,"output_tokens":128000}}"""
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking { provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context()) }
        }
        val row = audit.saved.single()
        assertEquals(AiCallStatus.MALFORMED_RESPONSE, row.status)
        assertEquals(128000, row.outputTokens)
        assertTrue(row.costUsd > 0, "truncated max-token call must count toward the spend cap")
    }
}
