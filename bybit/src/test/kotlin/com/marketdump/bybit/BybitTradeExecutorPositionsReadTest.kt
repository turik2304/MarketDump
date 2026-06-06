package com.marketdump.bybit

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.model.BybitMode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the fail-closed positions-read contract: a FAILED exchange read must surface, never be silently
 * collapsed to "flat". [BybitTradeExecutorImpl.getOpenPositionsOrNull] returns null on a failed read, while
 * [BybitTradeExecutorImpl.getOpenPositions] THROWS — so a safety-sensitive caller can never mistake a
 * transient error for "no open positions" (which under Bybit one-way mode would let it open and unintentionally
 * average into a live position).
 */
class BybitTradeExecutorPositionsReadTest {

    private val creds = BybitApiCredentials(BybitMode.DEMO, "k", "s", "test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val timeAck = """{"retCode":0,"retMsg":"OK","time":1700000000000}"""
    private val positionsError = """{"retCode":10001,"retMsg":"boom","time":1700000000000}"""

    /** MockEngine where the positions read fails (non-zero retCode → BybitApiException). */
    private fun failingExecutor(): BybitTradeExecutorImpl {
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") ->
                    respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                else -> respond(positionsError, HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)
        return BybitTradeExecutorImpl(client, InstrumentRegistry(client))
    }

    @Test
    fun `getOpenPositionsOrNull returns null on a failed positions read`() = runTest {
        assertNull(
            failingExecutor().getOpenPositionsOrNull(),
            "a failed read must return null (not empty) so callers can tell it apart from a confirmed-flat account",
        )
    }

    @Test
    fun `getOpenPositions throws on a failed positions read - never silently flat`() = runTest {
        val thrown = runCatching { failingExecutor().getOpenPositions() }.exceptionOrNull()
        assertTrue(
            thrown is IllegalStateException,
            "getOpenPositions must THROW on a failed read, not collapse to an empty (false-flat) list; was $thrown",
        )
    }
}
