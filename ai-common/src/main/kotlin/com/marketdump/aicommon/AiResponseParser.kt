package com.marketdump.aicommon

import kotlinx.serialization.json.Json

class AiResponseParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Converts a vendor's raw text response into [AiAnalysisOutputJson].
 *
 * Tolerates markdown fences (```json ... ```) and trailing whitespace because models
 * occasionally add them despite the system prompt forbidding it. Hard-fails on
 * structural/semantic violations — the caller persists MALFORMED_RESPONSE + rethrows.
 */
object AiResponseParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val fenceRegex = Regex("^```(?:json)?\\s*|```\\s*$", RegexOption.MULTILINE)

    fun parse(rawText: String): AiAnalysisOutputJson {
        val trimmed = rawText.trim()
        val stripped = fenceRegex.replace(trimmed, "").trim()
        if (stripped.isEmpty()) {
            throw AiResponseParseException("Empty response after fence stripping")
        }
        return try {
            json.decodeFromString(AiAnalysisOutputJson.serializer(), stripped)
        } catch (e: Exception) {
            throw AiResponseParseException("Failed to parse JSON response: ${e.message}", e)
        }
    }
}
