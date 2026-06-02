package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.model.BybitMode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BybitKlineProviderTest {

    private val creds = BybitApiCredentials(BybitMode.DEMO, "k", "s", "test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun providerReturning(body: String): BybitKlineProvider {
        val engine = MockEngine { respond(body, HttpStatusCode.OK, jsonHeaders) }
        return BybitKlineProvider(BybitRestClient(HttpClient(engine), creds))
    }

    @Test
    fun `maps reverse-chrono rows to oldest-newest candles, the still-forming newest is unconfirmed`() = runTest {
        // Confirmation is by close time vs now: place the newest row in the CURRENT hour (still forming) and
        // the older row in the PREVIOUS hour (closed). Open-ended query (no endTimeMs) ⇒ reference = now.
        val hourMs = 3_600_000L
        val now = System.currentTimeMillis()
        val formingStart = now - (now % hourMs) // current hour: started in the past, closes in the future
        val closedStart = formingStart - hourMs  // previous hour: fully closed
        // Bybit returns newest-first: row 0 is the latest (still-forming) interval.
        val body = """
            {"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[
              ["$formingStart","2.0","3.0","1.0","2.5","11","99"],
              ["$closedStart","1.0","2.0","0.5","1.5","10","98"]
            ]},"time":$now}
        """.trimIndent()

        val candles = providerReturning(body).getKlines("BTCUSDT", "60", 2)

        assertEquals(2, candles.size)
        // Oldest first — the previous, fully-closed hour.
        assertEquals(closedStart, candles[0].timestamp.toEpochMilliseconds())
        assertEquals(1.0, candles[0].open)
        assertEquals(1.5, candles[0].close)
        assertEquals(0.5, candles[0].low)
        assertTrue(candles[0].confirmed, "previous hour has closed → confirmed")
        // Newest last — the current hour, still forming.
        assertEquals(formingStart, candles[1].timestamp.toEpochMilliseconds())
        assertEquals(2.5, candles[1].close)
        assertEquals("60", candles[1].interval)
        assertEquals("BTCUSDT", candles[1].symbol)
        assertFalse(candles[1].confirmed, "current hour has not closed → unconfirmed")
    }

    @Test
    fun `confirmation is by close time vs now and is decoupled from a supplied endTimeMs`() = runTest {
        // Confirmation is the objective "has the candle closed by NOW", NOT "by the query bound". Supplying
        // endTimeMs (even = now) must not force-confirm the still-forming current candle, and must not
        // un-confirm an already-closed one. Older rows that closed long ago stay confirmed regardless.
        val hourMs = 3_600_000L
        val now = System.currentTimeMillis()
        val formingStart = now - (now % hourMs)  // current hour: not closed yet
        val closedStart = formingStart - hourMs   // previous hour: closed
        val body = """
            {"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[
              ["$formingStart","2.0","3.0","1.0","2.5","11","99"],
              ["$closedStart","1.0","2.0","0.5","1.5","10","98"]
            ]},"time":$now}
        """.trimIndent()

        val candles = providerReturning(body).getKlines("BTCUSDT", "60", 2, endTimeMs = now)

        assertTrue(candles[0].confirmed, "previous hour closed → confirmed even with endTimeMs set")
        assertFalse(candles[1].confirmed, "current hour not closed → unconfirmed despite endTimeMs = now")
    }

    @Test
    fun `an unsupported interval fails closed so candles are unconfirmed`() = runTest {
        // "M" (calendar month) has no fixed duration, so the close time cannot be computed. Rather than
        // approximate, the provider fails CLOSED: every row is unconfirmed and downstream filters drop it.
        val now = System.currentTimeMillis()
        val body = """
            {"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[
              ["1700000000000","2.0","3.0","1.0","2.5","11","99"],
              ["1690000000000","1.0","2.0","0.5","1.5","10","98"]
            ]},"time":$now}
        """.trimIndent()

        val candles = providerReturning(body).getKlines("BTCUSDT", "M", 2)

        assertEquals(2, candles.size)
        assertTrue(candles.none { it.confirmed }, "unsupported interval must fail closed (all unconfirmed)")
    }

    @Test
    fun `rejects a malformed row with the wrong field count`() = runTest {
        val body = """{"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[["1700000000000","1.0","2.0"]]},"time":1}"""
        val error = runCatching { providerReturning(body).getKlines("BTCUSDT", "60", 1) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException, "wrong-length row must be rejected, got $error")
    }

    @Test
    fun `rejects a non-numeric price field (fail-fast, no zero coercion)`() = runTest {
        val body = """{"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[["1700000000000","abc","2.0","0.5","1.5","10","98"]]},"time":1}"""
        val error = runCatching { providerReturning(body).getKlines("BTCUSDT", "60", 1) }.exceptionOrNull()
        assertTrue(error is IllegalStateException, "non-numeric price must be rejected, got $error")
    }
}
