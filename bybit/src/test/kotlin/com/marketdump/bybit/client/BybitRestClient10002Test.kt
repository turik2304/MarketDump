package com.marketdump.bybit.client

import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.model.BybitMode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Pins the clock-skew (retCode 10002) hardening: a signed request that is rejected for a stale
 * timestamp force-resyncs the clock and retries exactly once, recomputing only the timestamp +
 * signature. For createOrder the retry must resend the byte-identical body (same orderLinkId), so
 * Bybit dedups it — no double order.
 */
class BybitRestClient10002Test {

    private val creds = BybitApiCredentials(BybitMode.DEMO, "k", "s", "test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val timeAck = """{"retCode":0,"retMsg":"OK","time":1700000000000}"""
    private val err10002 =
        """{"retCode":10002,"retMsg":"invalid request, please check your server timestamp","time":1700000000000}"""

    private fun HttpRequestData.bodyText(): String = (body as TextContent).text

    @Test
    fun `createOrder force-resyncs and retries once on 10002, resending the identical body`() = runTest {
        val orderBodies = mutableListOf<String>()
        var orderAttempts = 0
        val orderOk =
            """{"retCode":0,"retMsg":"OK","result":{"orderId":"oid-1","orderLinkId":"olid-1"},"time":1700000000000}"""

        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") ->
                    respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/order/create") -> {
                    orderBodies += request.bodyText()
                    orderAttempts++
                    if (orderAttempts == 1) respond(err10002, HttpStatusCode.OK, jsonHeaders)
                    else respond(orderOk, HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)
        val requestBody =
            """{"category":"linear","symbol":"BTCUSDT","side":"Buy","orderType":"Market","qty":"0.01","orderLinkId":"olid-1"}"""

        val result = client.createOrder(requestBody)

        assertEquals("oid-1", result.orderId)
        assertEquals(2, orderAttempts, "order attempted exactly twice (initial + one 10002 retry)")
        assertEquals(2, orderBodies.size)
        assertEquals(orderBodies[0], orderBodies[1], "retry must resend the byte-identical body (same orderLinkId)")
    }

    @Test
    fun `signed GET retries once on 10002 then succeeds`() = runTest {
        var attempts = 0
        val walletOk =
            """{"retCode":0,"retMsg":"OK","result":{"list":[{"accountType":"UNIFIED","totalEquity":"100","totalAvailableBalance":"100","totalPerpUPL":"0"}]},"time":1}"""

        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") ->
                    respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/account/wallet-balance") -> {
                    attempts++
                    if (attempts == 1) respond(err10002, HttpStatusCode.OK, jsonHeaders)
                    else respond(walletOk, HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)

        val wallet = client.getWalletBalance()

        assertEquals("100", wallet.list.first().totalEquity)
        assertEquals(2, attempts, "wallet GET should retry exactly once after a 10002")
    }

    @Test
    fun `signed GET retries a transient transport error then succeeds (re-signed per attempt)`() = runTest {
        var attempts = 0
        val walletOk =
            """{"retCode":0,"retMsg":"OK","result":{"list":[{"accountType":"UNIFIED","totalEquity":"42","totalAvailableBalance":"42","totalPerpUPL":"0"}]},"time":1}"""

        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") ->
                    respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/account/wallet-balance") -> {
                    attempts++
                    if (attempts == 1) throw RuntimeException("transient network error")
                    respond(walletOk, HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)

        val wallet = client.getWalletBalance()

        assertEquals("42", wallet.list.first().totalEquity)
        assertEquals(2, attempts, "transient transport error should be retried once then succeed")
    }
}
