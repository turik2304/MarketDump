package com.marketdump.aicommon

/**
 * USD pricing per million tokens for a model. Operator-maintained: vendors shift prices
 * and retire models without notice. Thinking tokens are billed at output rates for
 * Anthropic and Google; OpenAI reports reasoning tokens inside output tokens, so its
 * [thinkingPerMTok] is null (not billed separately).
 */
data class ModelPricing(
    val inputPerMTok: Double,
    val outputPerMTok: Double,
    val thinkingPerMTok: Double? = null,
)

/**
 * Single source of truth for AI model id + pricing. DI modules reference [AiModel.id] and
 * [AiPricingCatalog] derives its table from these entries, so a model id and its price can
 * never drift apart — changing a model means editing one entry here.
 */
enum class AiModel(val id: String, val pricing: ModelPricing) {
    // Rates verified against vendor pricing pages on 2026-05-28 (USD per million tokens, standard tier).
    ANTHROPIC_OPUS("claude-opus-4-7", ModelPricing(inputPerMTok = 5.0, outputPerMTok = 25.0, thinkingPerMTok = 25.0)),
    OPENAI_GPT("gpt-5.5", ModelPricing(inputPerMTok = 5.0, outputPerMTok = 30.0, thinkingPerMTok = null)),
    GEMINI_PRO("gemini-3.1-pro-preview", ModelPricing(inputPerMTok = 2.0, outputPerMTok = 12.0, thinkingPerMTok = 12.0)),
}
