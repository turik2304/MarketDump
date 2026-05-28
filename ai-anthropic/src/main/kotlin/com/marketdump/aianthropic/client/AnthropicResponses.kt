package com.marketdump.aianthropic.client

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class AnthropicRequest(
    val model: String,
    val messages: List<AnthropicMessage>,
    @SerialName("max_tokens") val maxTokens: Int,
    val system: String,
    val thinking: AnthropicThinking? = null,
    @SerialName("output_config") val outputConfig: AnthropicOutputConfig? = null,
)

@Serializable
internal data class AnthropicMessage(val role: String, val content: String)

// Opus 4.7 uses adaptive thinking (type="adaptive"); the legacy enabled+budget_tokens form is
// rejected. Thinking depth is controlled by output_config.effort.
@Serializable
internal data class AnthropicThinking(
    val type: String,
    val display: String? = null,
)

@Serializable
internal data class AnthropicOutputConfig(
    val effort: String,
)

@Serializable
internal data class AnthropicResponse(
    val content: List<AnthropicContent> = emptyList(),
    val usage: AnthropicUsage? = null,
    val error: AnthropicError? = null,
    @SerialName("stop_reason") val stopReason: String? = null,
)

@Serializable
internal data class AnthropicContent(
    val type: String? = null,
    val text: String? = null,
)

@Serializable
internal data class AnthropicUsage(
    @SerialName("input_tokens") val inputTokens: Int = 0,
    @SerialName("output_tokens") val outputTokens: Int = 0,
    @SerialName("cache_creation_input_tokens") val cacheCreationInputTokens: Int? = null,
    @SerialName("cache_read_input_tokens") val cacheReadInputTokens: Int? = null,
)

@Serializable
internal data class AnthropicError(val type: String? = null, val message: String? = null)

internal fun AnthropicResponse.extractText(): String =
    content.filter { it.type == "text" || it.type == null }
        .mapNotNull { it.text }
        .joinToString("\n")
