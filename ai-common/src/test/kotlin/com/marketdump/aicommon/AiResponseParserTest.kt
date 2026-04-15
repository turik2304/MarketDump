package com.marketdump.aicommon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AiResponseParserTest {

    private val valid = """
        {
          "marketSentiment": "BULLISH",
          "confidenceScore": 0.72,
          "keyInsights": ["btc support holding"],
          "signals": [
            {
              "symbol": "BTCUSDT",
              "direction": "LONG",
              "confidence": 0.7,
              "rationale": "trend up",
              "timeHorizon": "MEDIUM"
            }
          ],
          "reasoning": "ok",
          "riskFactors": [],
          "timeHorizon": "MEDIUM"
        }
    """.trimIndent()

    @Test
    fun `parses clean json`() {
        val parsed = AiResponseParser.parse(valid)
        assertEquals("BULLISH", parsed.marketSentiment)
        assertEquals(0.72, parsed.confidenceScore)
        assertEquals(1, parsed.signals.size)
        assertEquals("BTCUSDT", parsed.signals[0].symbol)
    }

    @Test
    fun `strips json markdown fences`() {
        val fenced = "```json\n$valid\n```"
        val parsed = AiResponseParser.parse(fenced)
        assertEquals("BULLISH", parsed.marketSentiment)
    }

    @Test
    fun `strips generic code fences`() {
        val fenced = "```\n$valid\n```  "
        val parsed = AiResponseParser.parse(fenced)
        assertEquals("BULLISH", parsed.marketSentiment)
    }

    @Test
    fun `tolerates trailing whitespace and newlines`() {
        val padded = "\n\n$valid\n\n   "
        val parsed = AiResponseParser.parse(padded)
        assertEquals("BULLISH", parsed.marketSentiment)
    }

    @Test
    fun `empty string throws`() {
        assertThrows(AiResponseParseException::class.java) {
            AiResponseParser.parse("   ")
        }
    }

    @Test
    fun `malformed json throws`() {
        assertThrows(AiResponseParseException::class.java) {
            AiResponseParser.parse("{not: valid, json}")
        }
    }

    @Test
    fun `ignores unknown keys`() {
        val withExtra = valid.replace("\"reasoning\": \"ok\"", "\"reasoning\": \"ok\", \"unknownField\": 42")
        val parsed = AiResponseParser.parse(withExtra)
        assertEquals("ok", parsed.reasoning)
    }
}
