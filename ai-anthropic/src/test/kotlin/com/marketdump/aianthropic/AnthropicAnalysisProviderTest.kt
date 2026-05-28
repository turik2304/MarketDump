package com.marketdump.aianthropic

import com.marketdump.aianthropic.client.AnthropicClient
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

class AnthropicAnalysisProviderTest {

    private class CapturingAuditRepo : AiCallAuditRepository {
        val saved = mutableListOf<AiCallAudit>()
        override suspend fun save(audit: AiCallAudit) { saved.add(audit) }
        override suspend fun totalCostSince(since: Instant): Double = 0.0
        override suspend fun findRecent(provider: String?, limit: Int): List<AiCallAudit> = saved
    }

    private fun mockClient(status: HttpStatusCode, body: String): AnthropicClient {
        val engine = MockEngine { _ ->
            respond(ByteReadChannel(body), status, headersOf("Content-Type", "application/json"))
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return AnthropicClient(http, "test-key")
    }

    private fun context() = AnalysisContext(
        symbol = "BTCUSDT",
        timestamp = Clock.System.now(),
        recentEvents = emptyList(),
        cycleId = "cycle-1",
    )

    private val validOutput = """{"marketSentiment":"BEARISH","confidenceScore":0.6,"keyInsights":[],"signals":[],"reasoning":"r","riskFactors":[],"timeHorizon":"SHORT"}"""

    private fun provider(client: AnthropicClient, audit: CapturingAuditRepo) = AnthropicAnalysisProvider(
        name = "anthropic",
        modelId = "claude-opus-4-7",
        client = client,
        auditRepo = audit,
        config = AppConfig(),
    )

    @Test
    fun `success — persists SUCCESS audit with token counts and cost`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{"content":[{"type":"text","text":"$escaped"}],"usage":{"input_tokens":1500,"output_tokens":800}}"""
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context())
        assertEquals("anthropic", result.provider)
        val row = audit.saved.single()
        assertEquals(AiCallStatus.SUCCESS, row.status)
        assertEquals(1500, row.inputTokens)
        assertEquals(800, row.outputTokens)
        assertTrue(row.costUsd > 0)
    }

    @Test
    fun `rate limit — throws + persists RATE_LIMITED`() = runBlocking {
        val audit = CapturingAuditRepo()
        assertThrows(AiProviderCallException::class.java) {
            runBlocking {
                provider(mockClient(HttpStatusCode.TooManyRequests, """{"error":{"message":"rate"}}"""), audit)
                    .analyzeMarketData(context())
            }
        }
        assertEquals(AiCallStatus.RATE_LIMITED, audit.saved.single().status)
    }

    private fun capturingClient(captured: StringBuilder, body: String): AnthropicClient {
        val engine = MockEngine { request ->
            captured.append((request.body as TextContent).text)
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
        return AnthropicClient(http, "test-key")
    }

    @Test
    fun `request uses adaptive thinking + effort + max tokens, not legacy budget`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{"content":[{"type":"text","text":"$escaped"}],"usage":{"input_tokens":1,"output_tokens":1}}"""
        val captured = StringBuilder()
        provider(capturingClient(captured, body), CapturingAuditRepo()).analyzeMarketData(context())
        val req = captured.toString()
        assertTrue(req.contains("\"type\":\"adaptive\""), "thinking.type must be adaptive: $req")
        assertTrue(req.contains("\"effort\":\"xhigh\""), "output_config.effort must be xhigh: $req")
        assertTrue(req.contains("\"max_tokens\":128000"), "max_tokens must be 128000: $req")
        assertTrue(!req.contains("budget_tokens"), "must not send legacy budget_tokens: $req")
    }

    @Test
    fun `thinking block before text — extracts only the answer`() = runBlocking {
        val escaped = validOutput.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """{"content":[{"type":"thinking","thinking":"deliberating"},{"type":"text","text":"$escaped"}],"usage":{"input_tokens":1,"output_tokens":1}}"""
        val audit = CapturingAuditRepo()
        val result = provider(mockClient(HttpStatusCode.OK, body), audit).analyzeMarketData(context())
        assertEquals("anthropic", result.provider)
        assertEquals(AiCallStatus.SUCCESS, audit.saved.single().status)
    }

    @Test
    fun `stop_reason max_tokens — MALFORMED but still records billed cost`() = runBlocking {
        val body = """{"content":[{"type":"text","text":"truncated"}],"stop_reason":"max_tokens","usage":{"input_tokens":1000,"output_tokens":128000}}"""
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
