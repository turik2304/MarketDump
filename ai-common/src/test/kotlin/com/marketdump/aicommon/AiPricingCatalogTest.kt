package com.marketdump.aicommon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiPricingCatalogTest {

    @Test
    fun `unknown model returns zero cost (fail-open, operator updates catalog)`() {
        assertEquals(0.0, AiPricingCatalog.computeCost("unknown-xyz", 1000, 500, 100))
    }

    @Test
    fun `every AiModel id is priced in the catalog (guards id-or-price drift)`() {
        AiModel.entries.forEach { model ->
            assertNotNull(AiPricingCatalog.pricingFor(model.id), "no catalog pricing for ${model.id}")
            assertTrue(
                AiPricingCatalog.computeCost(model.id, 1000, 1000, null) > 0.0,
                "${model.id} computed zero cost — model id/price drift",
            )
        }
    }

    @Test
    fun `anthropic opus cost ignores thinking tokens (already inside output_tokens)`() {
        // 1000 input * $5/MTok = $0.005; 500 output * $25/MTok = $0.0125; thinking bundled in output, ignored; total $0.0175
        val cost = AiPricingCatalog.computeCost(AiModel.ANTHROPIC_OPUS.id, 1000, 500, 100)
        assertEquals(0.0175, cost, 1e-9)
    }

    @Test
    fun `openai gpt cost ignores thinking tokens (reasoning tokens already inside output)`() {
        // 1000 input * $5/MTok = $0.005; 500 output * $30/MTok = $0.015; thinking ignored; total $0.02
        val cost = AiPricingCatalog.computeCost(AiModel.OPENAI_GPT.id, 1000, 500, 1_000_000)
        assertEquals(0.02, cost, 1e-9)
    }

    @Test
    fun `gemini pro cost — input + candidates + thoughts`() {
        // 1000 input * $2/MTok = $0.002; 500 output * $12/MTok = $0.006; 100 thinking * $12/MTok = $0.0012; total $0.0092
        val cost = AiPricingCatalog.computeCost(AiModel.GEMINI_PRO.id, 1000, 500, 100)
        assertEquals(0.0092, cost, 1e-9)
    }

    @Test
    fun `null thinking tokens treated as zero`() {
        val with = AiPricingCatalog.computeCost(AiModel.ANTHROPIC_OPUS.id, 100, 100, 0)
        val without = AiPricingCatalog.computeCost(AiModel.ANTHROPIC_OPUS.id, 100, 100, null)
        assertEquals(with, without, 1e-12)
    }

    @Test
    fun `anthropic thinking tokens add no cost (bundled in output_tokens, not double-counted)`() {
        // Regression guard: Anthropic thinkingPerMTok is null, so even a large thinking count must add $0
        // (thinking is already inside output_tokens; billing it separately would double-count).
        val cost = AiPricingCatalog.computeCost(AiModel.ANTHROPIC_OPUS.id, 0, 0, 16_000)
        assertEquals(0.0, cost, 1e-9)
    }
}
