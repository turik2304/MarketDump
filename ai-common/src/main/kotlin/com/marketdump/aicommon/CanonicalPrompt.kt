package com.marketdump.aicommon

/**
 * Vendor-neutral representation of one prompt.
 *
 * The same [CanonicalPrompt] is wrapped by each vendor adapter into its native
 * request format (Anthropic messages + system, OpenAI responses API input, Google
 * contents + generationConfig). Keeping the prompt canonical gives a fair consensus
 * signal — any vendor underperformance is attributable to the model, not the prompt.
 */
data class CanonicalPrompt(
    val system: String,
    val task: String,
    val outputSchema: String,
) {
    /** Concatenated form suitable for hashing or diagnostic logging. */
    fun fullText(): String = "SYSTEM:\n$system\n\nTASK:\n$task\n\nOUTPUT_SCHEMA:\n$outputSchema"
}
