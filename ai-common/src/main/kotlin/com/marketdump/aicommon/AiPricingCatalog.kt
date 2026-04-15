package com.marketdump.aicommon

/**
 * Per-model USD pricing per million tokens.
 *
 * Values are operator-maintained: vendors shift prices and retire models without notice.
 * When observed cost drifts from catalog, update this table and re-test. Thinking tokens
 * are billed at output rates for Anthropic and Google; OpenAI reports reasoning_tokens
 * inside output_tokens so the `thinking` price isn't billed separately there.
 */
object AiPricingCatalog {

    data class ModelPricing(
        val inputPerMTok: Double,
        val outputPerMTok: Double,
        val thinkingPerMTok: Double? = null,
    )

    private val catalog: Map<String, ModelPricing> = mapOf(
        // Anthropic — thinking tokens billed at output rate
        "claude-opus-4-6" to ModelPricing(inputPerMTok = 15.0, outputPerMTok = 75.0, thinkingPerMTok = 75.0),

        // OpenAI — reasoning_tokens already counted inside output_tokens, no separate thinking price
        "gpt-5.4" to ModelPricing(inputPerMTok = 10.0, outputPerMTok = 40.0, thinkingPerMTok = null),

        // Google — thinkingTokenCount billed at output rate
        "gemini-3.1-pro-preview" to ModelPricing(inputPerMTok = 7.0, outputPerMTok = 21.0, thinkingPerMTok = 21.0),
    )

    fun pricingFor(modelId: String): ModelPricing? = catalog[modelId]

    fun computeCost(
        modelId: String,
        inputTokens: Int,
        outputTokens: Int,
        thinkingTokens: Int? = null,
    ): Double {
        val pricing = catalog[modelId] ?: return 0.0
        val inputCost = inputTokens * pricing.inputPerMTok / 1_000_000.0
        val outputCost = outputTokens * pricing.outputPerMTok / 1_000_000.0
        val thinkingCost = if (thinkingTokens != null && pricing.thinkingPerMTok != null) {
            thinkingTokens * pricing.thinkingPerMTok / 1_000_000.0
        } else {
            0.0
        }
        return inputCost + outputCost + thinkingCost
    }
}
