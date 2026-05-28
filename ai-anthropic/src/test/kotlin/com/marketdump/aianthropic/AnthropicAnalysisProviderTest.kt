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
}
