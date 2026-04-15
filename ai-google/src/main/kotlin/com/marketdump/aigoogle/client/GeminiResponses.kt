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
internal data class GeminiPart(val text: String)

@Serializable
internal data class GeminiGenerationConfig(
    val responseMimeType: String? = null,
    val thinkingConfig: GeminiThinkingConfig? = null,
    val maxOutputTokens: Int? = null,
)

@Serializable
internal data class GeminiThinkingConfig(val thinkingBudget: Int)

@Serializable
internal data class GeminiResponse(
    val candidates: List<GeminiCandidate> = emptyList(),
    val usageMetadata: GeminiUsageMetadata? = null,
    val error: GeminiError? = null,
)

@Serializable
internal data class GeminiCandidate(val content: GeminiContent? = null)

@Serializable
internal data class GeminiUsageMetadata(
    @SerialName("promptTokenCount") val promptTokenCount: Int = 0,
    @SerialName("candidatesTokenCount") val candidatesTokenCount: Int = 0,
    @SerialName("thoughtsTokenCount") val thoughtsTokenCount: Int? = null,
)

@Serializable
internal data class GeminiError(val code: Int? = null, val message: String? = null, val status: String? = null)

internal fun GeminiResponse.extractText(): String =
    candidates.firstOrNull()
        ?.content?.parts
        ?.joinToString("\n") { it.text }
        .orEmpty()
