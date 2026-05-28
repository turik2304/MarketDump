package com.marketdump.aigoogle.client

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class GeminiRequest(
    val contents: List<GeminiContent>,
    val systemInstruction: GeminiContent? = null,
    val generationConfig: GeminiGenerationConfig? = null,
)

@Serializable
internal data class GeminiContent(
    val role: String? = null,
    val parts: List<GeminiPart>,
)

@Serializable
internal data class GeminiPart(
    val text: String? = null,
    val thought: Boolean? = null,
)

@Serializable
internal data class GeminiGenerationConfig(
    val responseMimeType: String? = null,
    val thinkingConfig: GeminiThinkingConfig? = null,
    val maxOutputTokens: Int? = null,
)

// Gemini 3 replaced thinkingBudget with thinkingLevel; sending both is a 400. high = max reasoning.
@Serializable
internal data class GeminiThinkingConfig(val thinkingLevel: String)

@Serializable
internal data class GeminiResponse(
    val candidates: List<GeminiCandidate> = emptyList(),
    val usageMetadata: GeminiUsageMetadata? = null,
    val error: GeminiError? = null,
)

@Serializable
internal data class GeminiCandidate(
    val content: GeminiContent? = null,
    val finishReason: String? = null,
)

@Serializable
internal data class GeminiUsageMetadata(
    @SerialName("promptTokenCount") val promptTokenCount: Int = 0,
    @SerialName("candidatesTokenCount") val candidatesTokenCount: Int = 0,
    @SerialName("thoughtsTokenCount") val thoughtsTokenCount: Int? = null,
)

@Serializable
internal data class GeminiError(val code: Int? = null, val message: String? = null, val status: String? = null)

// Gemini 3 may return non-text parts (e.g. thought signatures) and, when thoughts are included,
// parts flagged thought=true. Skip both and read only the answer's text parts.
internal fun GeminiResponse.extractText(): String =
    candidates.firstOrNull()
        ?.content?.parts
        ?.filter { it.thought != true }
        ?.mapNotNull { it.text }
        ?.joinToString("\n")
        .orEmpty()
