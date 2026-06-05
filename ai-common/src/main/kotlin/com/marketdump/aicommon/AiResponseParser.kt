package com.marketdump.aicommon

import kotlinx.serialization.json.Json

class AiResponseParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Converts a vendor's raw text response into [AiAnalysisOutputJson].
 *
 * Tolerates markdown fences (```json ... ```), surrounding prose, and trailing junk
 * because models occasionally add them despite the system prompt forbidding it
 * (observed in prod: Gemini appends a stray duplicate `}` after the closed object, which
 * strict decoding rejects with "Expected EOF after parsing"). Decoding itself stays strict
 * (non-lenient) — we only narrow the input to the intended object, never relax its schema.
 * Hard-fails on structural/semantic violations — the caller persists MALFORMED_RESPONSE + rethrows.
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
        // Narrow to the first balanced top-level object so trailing/leading non-JSON
        // (stray `}`, prose, a second object) doesn't trip the strict "Expected EOF" check.
        // On no complete object, fall through to `stripped` so strict decode throws the
        // original, informative error.
        val candidate = extractFirstJsonObject(stripped) ?: stripped
        return try {
            json.decodeFromString(AiAnalysisOutputJson.serializer(), candidate)
        } catch (e: Exception) {
            throw AiResponseParseException("Failed to parse JSON response: ${e.message}", e)
        }
    }

    /**
     * Returns the substring spanning the first balanced top-level JSON object in [text]
     * — from its opening `{` to the matching `}` — or null if no complete object is present.
     * Brace counting ignores `{`/`}` inside string literals and honours backslash escapes,
     * so values like `"use the } here"` or escaped quotes don't fool the scan.
     */
    private fun extractFirstJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (c) {
                '\\' -> if (inString) escaped = true
                '"' -> inString = !inString
                '{' -> if (!inString) depth++
                '}' -> if (!inString) {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }
}
