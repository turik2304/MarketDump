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
    fun `maps reverse-chrono rows to oldest-newest candles, newest marked unconfirmed`() = runTest {
        // Bybit returns newest-first: row 0 is the latest (still-forming) interval.
        val body = """
            {"retCode":0,"retMsg":"OK","result":{"symbol":"BTCUSDT","category":"linear","list":[
              ["1700000600000","2.0","3.0","1.0","2.5","11","99"],
              ["1700000000000","1.0","2.0","0.5","1.5","10","98"]
            ]},"time":1700000600001}
        """.trimIndent()

        val candles = providerReturning(body).getKlines("BTCUSDT", "60", 2)

        assertEquals(2, candles.size)
        // Oldest first.
        assertEquals(1_700_000_000_000, candles[0].timestamp.toEpochMilliseconds())
        assertEquals(1.0, candles[0].open)
        assertEquals(1.5, candles[0].close)
        assertEquals(0.5, candles[0].low)
        assertTrue(candles[0].confirmed, "older candle is confirmed")
        // Newest last, still forming.
        assertEquals(1_700_000_600_000, candles[1].timestamp.toEpochMilliseconds())
        assertEquals(2.5, candles[1].close)
        assertEquals("60", candles[1].interval)
        assertEquals("BTCUSDT", candles[1].symbol)
        assertFalse(candles[1].confirmed, "newest candle is unconfirmed")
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
