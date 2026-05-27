package com.marketdump.core.config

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
    val BYBIT_API_KEY: String get() = System.getenv("BYBIT_API_KEY") ?: PLACEHOLDER_STRING
    val BYBIT_SECRET_KEY: String get() = System.getenv("BYBIT_SECRET_KEY") ?: PLACEHOLDER_STRING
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
}
