package com.marketdump.aicommon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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

    @Test
    fun `tolerates stray trailing brace`() {
        // Prod-observed Gemini failure: a complete object followed by a duplicate `}`.
        val parsed = AiResponseParser.parse("$valid\n}")
        assertEquals("BULLISH", parsed.marketSentiment)
        assertEquals(1, parsed.signals.size)
    }

    @Test
    fun `tolerates trailing prose after object`() {
        val parsed = AiResponseParser.parse("$valid\n\nNote: BTC looks strong here.")
        assertEquals("BULLISH", parsed.marketSentiment)
    }

    @Test
    fun `tolerates leading prose before object`() {
        val parsed = AiResponseParser.parse("Here is my analysis:\n$valid")
        assertEquals("BULLISH", parsed.marketSentiment)
    }

    @Test
    fun `ignores braces and escaped quotes inside string values`() {
        // Stray braces + an escaped quote inside a value must not fool the object scanner,
        // and a trailing brace after the object must still be dropped.
        val tricky = valid.replace(
            "\"rationale\": \"trend up\"",
            "\"rationale\": \"watch the } and { levels, breaks \\\"resistance\\\"\"",
        )
        val parsed = AiResponseParser.parse("$tricky\n}")
        assertEquals("BULLISH", parsed.marketSentiment)
        assertEquals("watch the } and { levels, breaks \"resistance\"", parsed.signals[0].rationale)
    }

    @Test
    fun `truncated object with no closing brace throws`() {
        assertThrows(AiResponseParseException::class.java) {
            AiResponseParser.parse("{ \"marketSentiment\": \"BULLISH\", \"confidenceScore\": 0.5 ")
        }
    }

    @Test
    fun `parseDetailed reports a clean response as not repaired`() {
        val r = AiResponseParser.parseDetailed(valid)
        assertEquals("BULLISH", r.output.marketSentiment)
        assertFalse(r.repaired)
        assertEquals(0, r.droppedChars)
    }

    @Test
    fun `parseDetailed flags repair and counts dropped chars on trailing junk`() {
        val r = AiResponseParser.parseDetailed("$valid\n}")
        assertTrue(r.repaired)
        assertEquals(2, r.droppedChars) // dropped the "\n}" after the complete object
        assertEquals("BULLISH", r.output.marketSentiment)
    }
}
