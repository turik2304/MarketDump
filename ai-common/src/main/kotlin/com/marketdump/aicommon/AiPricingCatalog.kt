package com.marketdump.aicommon

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/**
 * Per-model USD pricing per million tokens, derived from [AiModel] (the single source of
 * truth for model id + price). To add or reprice a model, edit [AiModel] — this catalog
 * updates automatically, so the id used by a provider can never drift from its price.
 */
object AiPricingCatalog {

    private val catalog: Map<String, ModelPricing> = AiModel.entries.associate { it.id to it.pricing }

    private val warnedMissingModels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun pricingFor(modelId: String): ModelPricing? = catalog[modelId]

    fun computeCost(
        modelId: String,
        inputTokens: Int,
        outputTokens: Int,
        thinkingTokens: Int? = null,
    ): Double {
        val pricing = catalog[modelId]
        if (pricing == null) {
            if (warnedMissingModels.add(modelId)) {
                logger.warn { "No pricing entry for model '$modelId'; recording cost as 0.0. Add it to AiModel." }
            }
            return 0.0
        }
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
