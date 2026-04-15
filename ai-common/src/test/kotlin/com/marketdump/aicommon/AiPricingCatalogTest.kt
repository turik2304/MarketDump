package com.marketdump.aicommon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiPricingCatalogTest {

    @Test
    fun `unknown model returns zero cost (fail-open, operator updates catalog)`() {
        assertEquals(0.0, AiPricingCatalog.computeCost("unknown-xyz", 1000, 500, 100))
    }

    @Test
    fun `claude opus 4-6 cost — input + output + thinking tokens`() {
        // 1000 input * $15/MTok = $0.015
        // 500 output * $75/MTok = $0.0375
        // 100 thinking * $75/MTok = $0.0075
        // total = $0.06
        val cost = AiPricingCatalog.computeCost("claude-opus-4-6", 1000, 500, 100)
        assertEquals(0.06, cost, 1e-9)
    }

    @Test
    fun `gpt-5-4 cost ignores thinking tokens (reasoning tokens already inside output)`() {
        // 1000 input * $10/MTok = $0.01
        // 500 output * $40/MTok = $0.02
        // thinking ignored (thinkingPerMTok=null)
        // total = $0.03
        val cost = AiPricingCatalog.computeCost("gpt-5.4", 1000, 500, 1_000_000)
        assertEquals(0.03, cost, 1e-9)
    }

    @Test
    fun `gemini 3-1 pro preview cost — input + candidates + thoughts`() {
        // 1000 input * $7/MTok = $0.007
        // 500 output * $21/MTok = $0.0105
        // 100 thinking * $21/MTok = $0.0021
        // total = $0.0196
        val cost = AiPricingCatalog.computeCost("gemini-3.1-pro-preview", 1000, 500, 100)
        assertEquals(0.0196, cost, 1e-9)
    }

    @Test
    fun `null thinking tokens treated as zero`() {
        val with = AiPricingCatalog.computeCost("claude-opus-4-6", 100, 100, 0)
        val without = AiPricingCatalog.computeCost("claude-opus-4-6", 100, 100, null)
        assertEquals(with, without, 1e-12)
    }

    @Test
    fun `thinking budget 16k at opus output rate approximates one dollar per call`() {
        // 16_000 thinking * $75/MTok = $1.20 — matches ADR risks analysis of worst-case-per-call
        val cost = AiPricingCatalog.computeCost("claude-opus-4-6", 0, 0, 16_000)
        assertEquals(1.20, cost, 1e-9)
        assertTrue(cost > 1.0, "16k thinking @ opus rates must exceed \$1")
    }
}
