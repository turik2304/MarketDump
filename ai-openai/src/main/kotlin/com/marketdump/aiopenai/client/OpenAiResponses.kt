package com.marketdump.aiopenai.client

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * OpenAI /v1/responses DTOs.
 *
 * Only fields we actually use are modeled; unknown keys are ignored.
 */
@Serializable
internal data class OpenAiRequest(
    val model: String,
    val input: List<OpenAiMessage>,
    val reasoning: OpenAiReasoning? = null,
    @SerialName("max_output_tokens") val maxOutputTokens: Int? = null,
)

@Serializable
internal data class OpenAiMessage(
    val role: String,
    val content: String,
)

@Serializable
internal data class OpenAiReasoning(val effort: String)

@Serializable
internal data class OpenAiResponse(
    val output: List<OpenAiOutputItem> = emptyList(),
    val usage: OpenAiUsage? = null,
    val error: OpenAiError? = null,
    val status: String? = null,
    @SerialName("incomplete_details") val incompleteDetails: OpenAiIncompleteDetails? = null,
)

@Serializable
internal data class OpenAiIncompleteDetails(val reason: String? = null)

@Serializable
internal data class OpenAiOutputItem(
    val type: String? = null,
    val content: List<OpenAiContent> = emptyList(),
)

@Serializable
internal data class OpenAiContent(
    val type: String? = null,
    val text: String? = null,
)

@Serializable
internal data class OpenAiUsage(
    @SerialName("input_tokens") val inputTokens: Int = 0,
    @SerialName("output_tokens") val outputTokens: Int = 0,
    @SerialName("output_tokens_details") val outputTokensDetails: OpenAiOutputTokensDetails? = null,
)

@Serializable
internal data class OpenAiOutputTokensDetails(
    @SerialName("reasoning_tokens") val reasoningTokens: Int? = null,
)

@Serializable
internal data class OpenAiError(
    val message: String? = null,
    val type: String? = null,
    val code: String? = null,
)

// Responses API: the output array interleaves reasoning items (which carry no text content) with
// the assistant message. Read only the message's output_text parts; skip reasoning entirely.
internal fun OpenAiResponse.extractText(): String =
    output.filter { it.type == null || it.type == "message" }
        .flatMap { it.content }
        .filter { it.type == "output_text" }
        .mapNotNull { it.text }
        .joinToString("\n")
