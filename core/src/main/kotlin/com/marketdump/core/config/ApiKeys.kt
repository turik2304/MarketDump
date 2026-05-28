package com.marketdump.core.config

import com.marketdump.core.model.BybitMode

private const val PLACEHOLDER_STRING = "replace-me"
private const val PLACEHOLDER_PHONE_NUMBER = "+10000000000"
private const val PLACEHOLDER_TELEGRAM_API_ID = 0
private const val DEFAULT_DB_HOST = "localhost"
private const val DEFAULT_DB_NAME = "marketdump"
private const val DEFAULT_DB_USER = "marketdump"
private const val DEFAULT_DB_PASSWORD = "replace-me"
private const val DEFAULT_DB_PORT = 5432

/**
 * Static API keys for local development (gitignored).
 *
 * Env vars win over hardcoded placeholders — set e.g. `ANTHROPIC_API_KEY` in the
 * deploy environment and the getter returns that; otherwise the placeholder is used.
 * `val get()` (not `const val`) is required so the getter runs at call time.
 */
object ApiKeys {
    val SANTIMENT_API_KEY: String get() = System.getenv("SANTIMENT_API_KEY") ?: PLACEHOLDER_STRING
    val OPENAI_API_KEY: String get() = System.getenv("OPENAI_API_KEY") ?: PLACEHOLDER_STRING
    val ANTHROPIC_API_KEY: String get() = System.getenv("ANTHROPIC_API_KEY") ?: PLACEHOLDER_STRING
    val GOOGLE_AI_API_KEY: String get() = System.getenv("GOOGLE_AI_API_KEY") ?: PLACEHOLDER_STRING

    val TELEGRAM_API_ID: Int
        get() = System.getenv("TELEGRAM_API_ID")?.toIntOrNull() ?: PLACEHOLDER_TELEGRAM_API_ID
    val TELEGRAM_API_HASH: String get() = System.getenv("TELEGRAM_API_HASH") ?: PLACEHOLDER_STRING
    val TELEGRAM_PHONE_NUMBER: String
        get() = System.getenv("TELEGRAM_PHONE_NUMBER") ?: PLACEHOLDER_PHONE_NUMBER

    val DB_HOST: String get() = System.getenv("DB_HOST") ?: DEFAULT_DB_HOST
    val DB_PORT: Int get() = System.getenv("DB_PORT")?.toIntOrNull() ?: DEFAULT_DB_PORT
    val DB_NAME: String get() = System.getenv("DB_NAME") ?: DEFAULT_DB_NAME
    val DB_USER: String get() = System.getenv("DB_USER") ?: DEFAULT_DB_USER
    val DB_PASSWORD: String get() = System.getenv("DB_PASSWORD") ?: DEFAULT_DB_PASSWORD

    /**
     * Resolve the Bybit API credential pair for [mode]. `bybitMode` is the single source of truth
     * for both the REST/WS endpoint and the keys: DEMO uses `BYBIT_DEMO_*`, PRODUCTION uses
     * `BYBIT_PROD_*`. There is NO legacy fallback. A blank
     * value or the `replace-me` placeholder counts as missing; a missing/partial pair fails fast
     * (the message names the env vars, never the secret values).
     */
    fun bybitCredentials(
        mode: BybitMode,
        env: Map<String, String> = System.getenv(),
    ): BybitApiCredentials {
        fun value(name: String): String? =
            env[name]?.trim()?.takeIf { it.isNotEmpty() && it != PLACEHOLDER_STRING }

        val (keyVar, secretVar) = when (mode) {
            BybitMode.DEMO -> "BYBIT_DEMO_API_KEY" to "BYBIT_DEMO_API_SECRET"
            BybitMode.PRODUCTION -> "BYBIT_PROD_API_KEY" to "BYBIT_PROD_API_SECRET"
        }
        val apiKey = value(keyVar)
        val secretKey = value(secretVar)
        check(apiKey != null && secretKey != null) {
            "Bybit credentials missing for bybitMode=$mode: set both $keyVar and $secretVar " +
                "(non-blank, not '$PLACEHOLDER_STRING')."
        }
        return BybitApiCredentials(mode, apiKey, secretKey, source = "${mode.name}_VARS")
    }
}

/**
 * Resolved Bybit API credential pair, selected by [BybitMode]. Intentionally NOT a `data class` —
 * the custom [toString] redacts the secrets so they can never leak into logs.
 */
class BybitApiCredentials(
    val mode: BybitMode,
    val apiKey: String,
    val secretKey: String,
    val source: String,
) {
    override fun toString(): String =
        "BybitApiCredentials(mode=$mode, source=$source, apiKey=***, secretKey=***)"
}
