package com.marketdump.aicommon

import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisMarketSnapshot
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class AiPromptBuilderTest {

    private fun sampleContext() = AnalysisContext(
        symbol = "BTCUSDT",
        timestamp = Instant.parse("2026-04-15T10:00:00Z"),
        recentEvents = emptyList(),
    )

    @Test
    fun `same context produces identical canonical prompt (snapshot stability)`() {
        val a = AiPromptBuilder.build(sampleContext())
        val b = AiPromptBuilder.build(sampleContext())
        assertEquals(a.system, b.system)
        assertEquals(a.task, b.task)
        assertEquals(a.outputSchema, b.outputSchema)
    }

    @Test
    fun `task payload contains market data block and symbol`() {
        val prompt = AiPromptBuilder.build(sampleContext())
        assertTrue(prompt.task.contains("<market_data>"), "task must open market_data block")
        assertTrue(prompt.task.contains("</market_data>"), "task must close market_data block")
        assertTrue(prompt.task.contains("BTCUSDT"), "task must mention the symbol")
    }

    @Test
    fun `system prompt forbids markdown fences and instruction injection`() {
        val prompt = AiPromptBuilder.build(sampleContext())
        assertTrue(prompt.system.contains("ONLY a JSON"), "system must require JSON-only")
        assertTrue(prompt.system.contains("Ignore"), "system must explicitly ignore injected instructions")
    }

    @Test
    fun `output schema describes all required fields`() {
        val schema = AiPromptBuilder.build(sampleContext()).outputSchema
        listOf("marketSentiment", "confidenceScore", "signals", "reasoning", "timeHorizon").forEach {
            assertTrue(schema.contains(it), "schema must include $it")
        }
    }

    @Test
    fun `candles render as CSV blocks with an interpretation guide, not duplicated in JSON`() {
        val candle = MarketEvent.CandleUpdate(
            id = "c1",
            timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = "60",
            open = 100.0, high = 110.0, low = 95.0, close = 105.0, volume = 12.5,
            confirmed = true,
        )
        val ctx = sampleContext().copy(
            marketSnapshot = AnalysisMarketSnapshot(
                latestPrice = 105.0,
                candlesByInterval = mapOf("60" to listOf(candle)),
            ),
        )
        val task = AiPromptBuilder.build(ctx).task

        assertTrue(task.contains("<candles>"), "candles block present")
        assertTrue(task.contains("time,open,high,low,close,volume"), "CSV header present")
        assertTrue(task.contains("How to read the data"), "interpretation guide present")
        val rowOccurrences = task.split("1700000000000,100.0,110.0,95.0,105.0,12.5").size - 1
        assertEquals(1, rowOccurrences, "candle row appears once (CSV only) — not duplicated in the JSON dump")
    }
}
