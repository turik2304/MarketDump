package com.marketdump.bybit.client

import com.marketdump.core.config.BybitApiCredentials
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val logger = KotlinLogging.logger {}
private const val MAX_RETRIES = 3
private const val RECV_WINDOW = 5000L

// Resync the local→Bybit clock offset before signing when the last sync is older than this.
// Keeps residual skew well under RECV_WINDOW even if the host clock (NTP) drifts.
private const val TIME_RESYNC_INTERVAL_MS = 5 * 60 * 1000L

// Bybit retCode for "invalid timestamp / recv_window" — a gateway-level pre-execution rejection
// (no order is placed), so it is safe to force-resync the clock and retry the signed call once.
private const val RET_CODE_TIMESTAMP = 10002

/**
 * HTTP client for Bybit REST API v5.
 *
 * Public endpoints (market data) require no authentication.
 * Private endpoints (trading, account) use HMAC-SHA256 signing via [BybitAuthSigner].
 *
 * All responses are parsed and validated — [BybitApiException] is thrown on non-zero retCode.
 * Transient failures (network, 5xx) are retried with exponential backoff (max 3 attempts).
 * Order creation is never retried on network/timeout errors (to prevent duplicate orders); the only
 * automatic retry is a single resend of the byte-identical body after a clock-skew 10002, which
 * Bybit rejects pre-execution and dedups by orderLinkId.
 *
 * @param credentials Mode-selected API key pair; [BybitApiCredentials.mode] controls the base URL
 *   (Demo api-demo.bybit.com vs Production api.bybit.com).
 */
internal class BybitRestClient(
    private val httpClient: HttpClient,
    private val credentials: BybitApiCredentials,
) {
    private val apiKey = credentials.apiKey
    private val secretKey = credentials.secretKey
    private val baseUrl = BybitEndpoints.restBaseUrl(credentials.mode)
    // Strict, fail-fast: drop unknown keys, but throw on a missing/null/wrong-typed MODELED field.
    private val json = Json { ignoreUnknownKeys = true }

    // Local→Bybit clock offset (ms): a signed request's X-BAPI-TIMESTAMP = System.currentTimeMillis() + clockOffsetMs.
    // Bybit rejects a signed request whose timestamp is >recvWindow off its server clock with retCode 10002,
    // which silently breaks every private call (positions, closed-PnL, order placement) when the host clock
    // drifts (e.g. NTP not running). We sync to Bybit server time so signing survives drift. See [ensureClockSynced].
    @Volatile private var clockOffsetMs: Long = 0L
    @Volatile private var lastTimeSyncMs: Long = 0L
    private val timeSyncMutex = Mutex()

    // --- Public endpoints (no auth) ---

    suspend fun getInstrumentsInfo(category: String = "linear", symbol: String? = null): BybitInstrumentResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
        }
        return decodeResponse(publicGet("/v5/market/instruments-info?$params"))
    }

    suspend fun getTickers(category: String = "linear", symbol: String? = null): BybitTickerResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
        }
        return decodeResponse(publicGet("/v5/market/tickers?$params"))
    }

    suspend fun getKlines(category: String = "linear", symbol: String, interval: String, limit: Int = 200): BybitKlineResult {
        return decodeResponse(publicGet("/v5/market/kline?category=$category&symbol=$symbol&interval=$interval&limit=$limit"))
    }

    // --- Private endpoints (signed) ---

    suspend fun createOrder(requestBody: String): BybitOrderResult {
        return decodeResponse(privatePost("/v5/order/create", requestBody))
    }

    suspend fun cancelOrder(category: String, symbol: String, orderId: String) {
        val requestBody = buildJsonObject {
            put("category", category)
            put("symbol", symbol)
            put("orderId", orderId)
        }.toString()
        val body = privatePost("/v5/order/cancel", requestBody)
        checkAckResponse(body)
    }

    suspend fun cancelAllOrders(category: String, symbol: String) {
        val requestBody = buildJsonObject {
            put("category", category)
            put("symbol", symbol)
        }.toString()
        val body = privatePost("/v5/order/cancel-all", requestBody)
        checkAckResponse(body)
    }

    suspend fun getPositions(category: String = "linear", symbol: String? = null): BybitPositionResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
            append("&settleCoin=USDT")
        }
        return decodeResponse(privateGet("/v5/position/list?$params"))
    }

    suspend fun setLeverage(category: String = "linear", symbol: String, buyLeverage: String, sellLeverage: String) {
        val requestBody = buildJsonObject {
            put("category", category)
            put("symbol", symbol)
            put("buyLeverage", buyLeverage)
            put("sellLeverage", sellLeverage)
        }.toString()
        val body = privatePost("/v5/position/set-leverage", requestBody)
        checkAckResponse(body)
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
    ) {
        val requestBody = buildJsonObject {
            put("category", category)
            put("symbol", symbol)
            put("slTriggerBy", slTriggerBy)
            if (takeProfit != null) put("takeProfit", takeProfit)
            if (stopLoss != null) put("stopLoss", stopLoss)
            if (trailingStop != null) put("trailingStop", trailingStop)
            if (tpslMode != null) put("tpslMode", tpslMode)
            if (tpSize != null) put("tpSize", tpSize)
            if (slSize != null) put("slSize", slSize)
        }.toString()
        val body = privatePost("/v5/position/trading-stop", requestBody)
        checkAckResponse(body)
    }

    suspend fun getWalletBalance(accountType: String = "UNIFIED"): BybitWalletResult {
        return decodeResponse(privateGet("/v5/account/wallet-balance?accountType=$accountType"))
    }

    suspend fun getOpenOrders(category: String = "linear", symbol: String? = null): BybitOpenOrderResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
            else if (category == "linear") append("&settleCoin=USDT")
        }
        return decodeResponse(privateGet("/v5/order/realtime?$params"))
    }

    suspend fun getClosedPnl(
        category: String = "linear",
        symbol: String? = null,
        startTime: Long? = null,
        endTime: Long? = null,
        limit: Int = 50,
    ): BybitClosedPnlResult {
        val params = buildString {
            append("category=$category")
            if (symbol != null) append("&symbol=$symbol")
            if (startTime != null) append("&startTime=$startTime")
            if (endTime != null) append("&endTime=$endTime")
            append("&limit=$limit")
        }
        return decodeResponse(privateGet("/v5/position/closed-pnl?$params"))
    }

    // --- HTTP helpers ---

    private suspend fun publicGet(path: String): String {
        return retryOnTransient {
            httpClient.get("$baseUrl$path").bodyAsText()
        }
    }

    /**
     * Keep [clockOffsetMs] fresh before signing. Bybit rejects a signed request whose X-BAPI-TIMESTAMP
     * is more than recvWindow (5s) from its server clock with retCode 10002, silently breaking every
     * private call when the host clock drifts. We sync to Bybit server time (`/v5/market/time`, public &
     * unsigned) lazily before the first signed call and refresh every [TIME_RESYNC_INTERVAL_MS]. A sync
     * failure keeps the last known offset and is retried on the next call — it never throws, so a flaky
     * time endpoint can't block trading.
     */
    private suspend fun ensureClockSynced(force: Boolean = false) {
        if (!force && lastTimeSyncMs != 0L && System.currentTimeMillis() - lastTimeSyncMs < TIME_RESYNC_INTERVAL_MS) return
        timeSyncMutex.withLock {
            // Re-check inside the lock: another coroutine may have synced while we waited.
            // A forced resync (after a 10002) always refreshes, bypassing the throttle.
            if (!force && lastTimeSyncMs != 0L && System.currentTimeMillis() - lastTimeSyncMs < TIME_RESYNC_INTERVAL_MS) return@withLock
            runCatching {
                val ack = json.decodeFromString<BybitAckResponse>(publicGet("/v5/market/time"))
                clockOffsetMs = ack.time - System.currentTimeMillis()
                lastTimeSyncMs = System.currentTimeMillis()
                logger.info { "Bybit server-time synced: offset=${clockOffsetMs}ms (recvWindow=${RECV_WINDOW}ms)" }
            }.onFailure {
                logger.warn { "Bybit server-time sync failed (keeping offset=${clockOffsetMs}ms): ${it.message}" }
            }
        }
    }

    private suspend fun privateGet(path: String): String {
        val queryString = path.substringAfter("?", "")
        return executeSigned(queryString) { timestamp, signature ->
            retryOnTransient {
                httpClient.get("$baseUrl$path") {
                    header("X-BAPI-API-KEY", apiKey)
                    header("X-BAPI-TIMESTAMP", timestamp.toString())
                    header("X-BAPI-SIGN", signature)
                    header("X-BAPI-RECV-WINDOW", RECV_WINDOW.toString())
                }.bodyAsText()
            }
        }
    }

    private suspend fun privatePost(path: String, body: String): String =
        // No network/timeout retry here (would risk duplicate orders); executeSigned only re-sends
        // the SAME body once on a clock-skew 10002, recomputing just the timestamp + signature.
        executeSigned(body) { timestamp, signature ->
            httpClient.post("$baseUrl$path") {
                contentType(ContentType.Application.Json)
                header("X-BAPI-API-KEY", apiKey)
                header("X-BAPI-TIMESTAMP", timestamp.toString())
                header("X-BAPI-SIGN", signature)
                header("X-BAPI-RECV-WINDOW", RECV_WINDOW.toString())
                setBody(body)
            }.bodyAsText()
        }

    /**
     * Run a signed request, recomputing the timestamp + signature on EACH attempt. If the response
     * carries the clock-skew [RET_CODE_TIMESTAMP] (10002), force-resync the clock and retry exactly
     * once. [payloadForSign] (GET query string / POST body) is identical across attempts, so a
     * retried order resends a byte-identical body — Bybit dedups by orderLinkId (no double-order).
     */
    private suspend fun executeSigned(
        payloadForSign: String,
        block: suspend (timestamp: Long, signature: String) -> String,
    ): String {
        ensureClockSynced()
        val body = signAndRun(payloadForSign, block)
        if (!isClockSkewError(body)) return body

        logger.warn { "Bybit signed request rejected with $RET_CODE_TIMESTAMP (clock skew); force-resyncing and retrying once" }
        ensureClockSynced(force = true)
        return signAndRun(payloadForSign, block)
    }

    private suspend fun signAndRun(
        payloadForSign: String,
        block: suspend (timestamp: Long, signature: String) -> String,
    ): String {
        val timestamp = System.currentTimeMillis() + clockOffsetMs
        val signature = BybitAuthSigner.signRest(timestamp, apiKey, secretKey, RECV_WINDOW, payloadForSign)
        return block(timestamp, signature)
    }

    /** True when [body] decodes to a Bybit ack carrying the clock-skew retCode. Never throws. */
    private fun isClockSkewError(body: String): Boolean =
        runCatching { json.decodeFromString<BybitAckResponse>(body).retCode == RET_CODE_TIMESTAMP }
            .getOrDefault(false)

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

    /**
     * Decode a Bybit response that carries a typed [result] payload.
     *
     * Bybit returns `retCode != 0` with `result: {}` on every error (auth, IP allowlist,
     * permissions, account-type mismatches, etc.). Naively decoding `BybitResponse<T>`
     * crashes on the empty `result` before the caller can inspect `retCode`, masking the
     * real error as a kotlinx.serialization stacktrace.
     *
     * This helper checks `retCode` first via the field-light [BybitAckResponse], throws
     * [BybitApiException] with the raw body snippet on error, and only deserializes the
     * typed result once `retCode == 0`.
     */
    private inline fun <reified T> decodeResponse(body: String): T {
        val ack = json.decodeFromString<BybitAckResponse>(body)
        if (ack.retCode != 0) {
            logger.warn { "Bybit API error ${ack.retCode}: ${ack.retMsg} (body: ${body.take(500)})" }
            throw BybitApiException(ack.retCode, ack.retMsg)
        }
        return json.decodeFromString<BybitResponse<T>>(body).result
    }

    private fun checkAckResponse(body: String) {
        val ack = json.decodeFromString<BybitAckResponse>(body)
        if (ack.retCode != 0) {
            throw BybitApiException(ack.retCode, ack.retMsg)
        }
    }
}

internal class BybitApiException(val code: Int, message: String) : RuntimeException("Bybit API error $code: $message")
