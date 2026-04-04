package com.marketdump.bybit.client

import com.marketdump.core.model.BybitMode
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger {}
private const val MAX_RETRIES = 3
private const val RECV_WINDOW = 5000L

internal class BybitRestClient(
    private val httpClient: HttpClient,
    private val apiKey: String,
    private val secretKey: String,
    private val mode: BybitMode,
) {
    private val baseUrl = BybitEndpoints.restBaseUrl(mode)
    private val json = Json { ignoreUnknownKeys = true }

    // --- Public endpoints (no auth) ---

    suspend fun getInstrumentsInfo(category: String = "linear", symbol: String? = null): BybitInstrumentResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
        }
        val body = publicGet("/v5/market/instruments-info?$params")
        val response = json.decodeFromString<BybitResponse<BybitInstrumentResult>>(body)
        checkResponse(response)
        return response.result
    }

    suspend fun getTickers(category: String = "linear", symbol: String? = null): BybitTickerResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
        }
        val body = publicGet("/v5/market/tickers?$params")
        val response = json.decodeFromString<BybitResponse<BybitTickerResult>>(body)
        checkResponse(response)
        return response.result
    }

    suspend fun getKlines(category: String = "linear", symbol: String, interval: String, limit: Int = 200): BybitKlineResult {
        val body = publicGet("/v5/market/kline?category=$category&symbol=$symbol&interval=$interval&limit=$limit")
        val response = json.decodeFromString<BybitResponse<BybitKlineResult>>(body)
        checkResponse(response)
        return response.result
    }

    // --- Private endpoints (signed) ---

    suspend fun createOrder(requestBody: String): BybitOrderResult {
        val body = privatePost("/v5/order/create", requestBody)
        val response = json.decodeFromString<BybitResponse<BybitOrderResult>>(body)
        checkResponse(response)
        return response.result
    }

    suspend fun cancelOrder(category: String, symbol: String, orderId: String): String {
        val requestBody = """{"category":"$category","symbol":"$symbol","orderId":"$orderId"}"""
        return privatePost("/v5/order/cancel", requestBody)
    }

    suspend fun cancelAllOrders(category: String, symbol: String): String {
        val requestBody = """{"category":"$category","symbol":"$symbol"}"""
        return privatePost("/v5/order/cancel-all", requestBody)
    }

    suspend fun getPositions(category: String = "linear", symbol: String? = null): BybitPositionResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
            append("&settleCoin=USDT")
        }
        val body = privateGet("/v5/position/list?$params")
        val response = json.decodeFromString<BybitResponse<BybitPositionResult>>(body)
        checkResponse(response)
        return response.result
    }

    suspend fun setLeverage(category: String = "linear", symbol: String, buyLeverage: String, sellLeverage: String): String {
        val requestBody = """{"category":"$category","symbol":"$symbol","buyLeverage":"$buyLeverage","sellLeverage":"$sellLeverage"}"""
        return privatePost("/v5/position/set-leverage", requestBody)
    }

    suspend fun setTradingStop(
        category: String = "linear",
        symbol: String,
        takeProfit: String? = null,
        stopLoss: String? = null,
        trailingStop: String? = null,
        tpslMode: String? = null,
        tpSize: String? = null,
        slSize: String? = null,
        slTriggerBy: String = "MarkPrice",
    ): String {
        val fields = mutableListOf("\"category\":\"$category\"", "\"symbol\":\"$symbol\"", "\"slTriggerBy\":\"$slTriggerBy\"")
        if (takeProfit != null) fields.add("\"takeProfit\":\"$takeProfit\"")
        if (stopLoss != null) fields.add("\"stopLoss\":\"$stopLoss\"")
        if (trailingStop != null) fields.add("\"trailingStop\":\"$trailingStop\"")
        if (tpslMode != null) fields.add("\"tpslMode\":\"$tpslMode\"")
        if (tpSize != null) fields.add("\"tpSize\":\"$tpSize\"")
        if (slSize != null) fields.add("\"slSize\":\"$slSize\"")
        return privatePost("/v5/position/trading-stop", "{${fields.joinToString(",")}}")
    }

    suspend fun getWalletBalance(accountType: String = "UNIFIED"): BybitWalletResult {
        val body = privateGet("/v5/account/wallet-balance?accountType=$accountType")
        val response = json.decodeFromString<BybitResponse<BybitWalletResult>>(body)
        checkResponse(response)
        return response.result
    }

    suspend fun getOpenOrders(category: String = "linear", symbol: String? = null): BybitOpenOrderResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
        }
        val body = privateGet("/v5/order/realtime?$params")
        val response = json.decodeFromString<BybitResponse<BybitOpenOrderResult>>(body)
        checkResponse(response)
        return response.result
    }

    // --- HTTP helpers ---

    private suspend fun publicGet(path: String): String {
        return retryOnTransient {
            httpClient.get("$baseUrl$path").bodyAsText()
        }
    }

    private suspend fun privateGet(path: String): String {
        val timestamp = System.currentTimeMillis()
        val queryString = path.substringAfter("?", "")
        val signature = BybitAuthSigner.signRest(timestamp, apiKey, secretKey, RECV_WINDOW, queryString)

        return retryOnTransient {
            httpClient.get("$baseUrl$path") {
                header("X-BAPI-API-KEY", apiKey)
                header("X-BAPI-TIMESTAMP", timestamp.toString())
                header("X-BAPI-SIGN", signature)
                header("X-BAPI-RECV-WINDOW", RECV_WINDOW.toString())
            }.bodyAsText()
        }
    }

    private suspend fun privatePost(path: String, body: String): String {
        val timestamp = System.currentTimeMillis()
        val signature = BybitAuthSigner.signRest(timestamp, apiKey, secretKey, RECV_WINDOW, body)

        return httpClient.post("$baseUrl$path") {
            contentType(ContentType.Application.Json)
            header("X-BAPI-API-KEY", apiKey)
            header("X-BAPI-TIMESTAMP", timestamp.toString())
            header("X-BAPI-SIGN", signature)
            header("X-BAPI-RECV-WINDOW", RECV_WINDOW.toString())
            setBody(body)
        }.bodyAsText()
    }

    private suspend fun <T> retryOnTransient(block: suspend () -> T): T {
        var lastException: Exception? = null
        for (attempt in 1..MAX_RETRIES) {
            try {
                return block()
            } catch (e: Exception) {
                lastException = e
                if (attempt < MAX_RETRIES) {
                    val backoffMs = (1L shl (attempt - 1)) * 1000
                    logger.warn { "Bybit request failed (attempt $attempt/$MAX_RETRIES), retrying in ${backoffMs}ms: ${e.message}" }
                    delay(backoffMs)
                }
            }
        }
        throw lastException ?: RuntimeException("Exhausted retries")
    }

    private fun checkResponse(response: BybitResponse<*>) {
        if (response.retCode != 0) {
            throw BybitApiException(response.retCode, response.retMsg)
        }
    }
}

internal class BybitApiException(val code: Int, message: String) : RuntimeException("Bybit API error $code: $message")
