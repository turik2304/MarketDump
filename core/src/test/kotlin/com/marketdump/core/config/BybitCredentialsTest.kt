package com.marketdump.core.config

import com.marketdump.core.model.BybitMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BybitCredentialsTest {

    private val demoPair = mapOf(
        "BYBIT_DEMO_API_KEY" to "demo-key",
        "BYBIT_DEMO_API_SECRET" to "demo-secret",
    )
    private val prodPair = mapOf(
        "BYBIT_PROD_API_KEY" to "prod-key",
        "BYBIT_PROD_API_SECRET" to "prod-secret",
    )
    private val legacyPair = mapOf(
        "BYBIT_API_KEY" to "legacy-key",
        "BYBIT_SECRET_KEY" to "legacy-secret",
    )

    @Test
    fun `DEMO selects demo pair even when prod and legacy are present`() {
        val creds = ApiKeys.bybitCredentials(BybitMode.DEMO, demoPair + prodPair + legacyPair)
        assertEquals(BybitMode.DEMO, creds.mode)
        assertEquals("demo-key", creds.apiKey)
        assertEquals("demo-secret", creds.secretKey)
        assertEquals("DEMO_VARS", creds.source)
    }

    @Test
    fun `PRODUCTION selects prod pair even when demo is present`() {
        val creds = ApiKeys.bybitCredentials(BybitMode.PRODUCTION, prodPair + demoPair)
        assertEquals(BybitMode.PRODUCTION, creds.mode)
        assertEquals("prod-key", creds.apiKey)
        assertEquals("prod-secret", creds.secretKey)
        assertEquals("PRODUCTION_VARS", creds.source)
    }

    @Test
    fun `DEMO with only legacy vars throws (no fallback)`() {
        assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(BybitMode.DEMO, legacyPair)
        }
    }

    @Test
    fun `PRODUCTION with only legacy vars throws (no fallback)`() {
        assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(BybitMode.PRODUCTION, legacyPair)
        }
    }

    @Test
    fun `partial pair with missing secret throws`() {
        assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(BybitMode.DEMO, mapOf("BYBIT_DEMO_API_KEY" to "demo-key"))
        }
    }

    @Test
    fun `partial pair with blank secret throws`() {
        assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(
                BybitMode.DEMO,
                mapOf("BYBIT_DEMO_API_KEY" to "demo-key", "BYBIT_DEMO_API_SECRET" to "   "),
            )
        }
    }

    @Test
    fun `placeholder value is treated as missing`() {
        assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(
                BybitMode.DEMO,
                mapOf("BYBIT_DEMO_API_KEY" to "replace-me", "BYBIT_DEMO_API_SECRET" to "replace-me"),
            )
        }
    }

    @Test
    fun `thrown message names the env vars`() {
        val ex = assertThrows(IllegalStateException::class.java) {
            ApiKeys.bybitCredentials(BybitMode.PRODUCTION, emptyMap())
        }
        val msg = ex.message.orEmpty()
        assertTrue(msg.contains("BYBIT_PROD_API_KEY"), "expected message to name the api key var, got: $msg")
        assertTrue(msg.contains("BYBIT_PROD_API_SECRET"), "expected message to name the secret var, got: $msg")
    }

    @Test
    fun `toString redacts key and secret`() {
        val creds = ApiKeys.bybitCredentials(BybitMode.DEMO, demoPair)
        val rendered = creds.toString()
        assertFalse(rendered.contains("demo-key"), "toString leaked apiKey: $rendered")
        assertFalse(rendered.contains("demo-secret"), "toString leaked secretKey: $rendered")
        assertTrue(rendered.contains("DEMO_VARS"), "expected source in toString, got: $rendered")
    }
}
