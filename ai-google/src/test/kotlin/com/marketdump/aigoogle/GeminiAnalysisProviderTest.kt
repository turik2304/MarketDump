package com.marketdump.aigoogle

import com.marketdump.aigoogle.client.GeminiClient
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

class GeminiAnalysisProviderTest {

    private class CapturingAuditRepo : AiCallAuditRepository {
        val saved = mutableListOf<AiCallAudit>()
        override suspend fun save(audit: AiCallAudit) { saved.add(audit) }
        override suspend fun totalCostSince(since: Instant): Double = 0.0
        override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = saved
    }

    private fun mockClient(status: HttpStatusCode, body: String): GeminiClient {
        val engine = MockEngine { _ ->
            respond(ByteReadChannel(body), status, headersOf("Content-Type", "application/json"))
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return GeminiClient(http, "test-key")
    }

    private fun context() = AnalysisContext(
        symbol = "ETHUSDT",
        timestamp = Clock.System.now(),
        recentEvents = emptyList(),
        cycleId = "cycle-2",
    )

    private val validOutput = """{"marketSentiment":"NEUTRAL","confidenceScore":0.4,"keyInsights":[],"signals":[],"reasoning":"r","riskFactors":[],"timeHorizon":"MEDIUM"}"""

    private fun provider(client: GeminiClient, audit: CapturingAuditRepo) = GeminiAnalysisProvider(
        name = "gemini",
        modelId = "gemini-3.1-pro-preview",
        client = client,
        auditRepo = audit,
        config = AppConfig(),
    )

    @Test
    fun `success — persists SUCCESS audit with thoughts tokens and positive cost`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{
          "candidates":[{"content":{"parts":[{"text":"$escaped"}]}}],
          "usageMetadata":{"promptTokenCount":2000,"candidatesTokenCount":600,"thoughtsTokenCount":400}
        }""".trimIndent()
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context())
        assertEquals("gemini", result.provider)
        val row = audit.saved.single()
        assertEquals(AiCallStatus.SUCCESS, row.status)
        assertEquals(2000, row.inputTokens)
        assertEquals(600, row.outputTokens)
        assertEquals(400, row.thinkingTokens)
        assertTrue(row.costUsd > 0)
    }

    @Test
    fun `404 — persists MODEL_NOT_FOUND + throws`() = runBlocking {
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.NotFound, """{"error":{"code":404,"message":"not found"}}"""), audit)
                    .analyzeMarketData(context())
            }
        }
        assertEquals(AiCallStatus.MODEL_NOT_FOUND, audit.saved.single().status)
    }

    private fun capturingClient(captured: StringBuilder, body: String): GeminiClient {
        val engine = MockEngine { request ->
            captured.append((request.body as TextContent).text)
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return GeminiClient(http, "test-key")
    }

    @Test
    fun `request sends thinkingLevel and maxOutputTokens, not legacy thinkingBudget`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{"candidates":[{"content":{"parts":[{"text":"$escaped"}]}}],"usageMetadata":{"promptTokenCount":1,"candidatesTokenCount":1}}"""
        val captured = StringBuilder()
        provider(capturingClient(captured, body), CapturingAuditRepo()).analyzeMarketData(context())
        val req = captured.toString()
        assertTrue(req.contains("\"thinkingLevel\":\"high\""), "thinkingLevel must be high: $req")
        assertTrue(req.contains("\"maxOutputTokens\":65536"), "maxOutputTokens must be 65536: $req")
        assertTrue(!req.contains("thinkingBudget"), "must not send legacy thinkingBudget: $req")
    }

    @Test
    fun `thought part and non-text part are skipped — answer extracted`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{"candidates":[{"content":{"parts":[{"thought":true,"text":"reasoning"},{"thoughtSignature":"sig"},{"text":"$escaped"}]}}],"usageMetadata":{"promptTokenCount":1,"candidatesTokenCount":1,"thoughtsTokenCount":2}}"""
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context())
        assertEquals("gemini", result.provider)
        assertEquals(AiCallStatus.SUCCESS, audit.saved.single().status)
    }

    @Test
    fun `finishReason MAX_TOKENS — MALFORMED but still records billed cost`() = runBlocking {
        val body = """{"candidates":[{"content":{"parts":[{"text":"partial"}]},"finishReason":"MAX_TOKENS"}],"usageMetadata":{"promptTokenCount":1000,"candidatesTokenCount":65536}}"""
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking { provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context()) }
        }
        val row = audit.saved.single()
        assertEquals(AiCallStatus.MALFORMED_RESPONSE, row.status)
        assertEquals(65536, row.outputTokens)
        assertTrue(row.costUsd > 0, "truncated max-token call must count toward the spend cap")
    }
}
