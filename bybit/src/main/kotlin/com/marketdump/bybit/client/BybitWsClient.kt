package com.marketdump.bybit.client

import com.marketdump.core.config.BybitApiCredentials
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.math.min

private val logger = KotlinLogging.logger {}
private const val PING_INTERVAL_MS = 20_000L
private const val MAX_RECONNECT_ATTEMPTS = 100
private const val MAX_BACKOFF_MS = 30_000L

/**
 * WebSocket connection manager for Bybit public and private streams.
 *
 * Public streams deliver market data (tickers, klines, liquidations) from production
 * even in demo mode. Private streams (positions, wallet, executions, orders) use
 * demo or production endpoints based on the resolved [BybitApiCredentials.mode].
 *
 * Features:
 * - Automatic reconnection with exponential backoff (1s→30s, max 100 attempts)
 * - Heartbeat ping every 20 seconds
 * - Auth verification before subscribing to private topics
 * - Duplicate-start protection (cancels existing job before reconnecting)
 *
 * All received messages are forwarded to [messages] channel for processing by [BybitCollectorImpl].
 */
internal class BybitWsClient(
    private val httpClient: HttpClient,
    private val credentials: BybitApiCredentials,
) {
    private val mode = credentials.mode
    private val apiKey = credentials.apiKey
    private val secretKey = credentials.secretKey
    private val messageChannel = Channel<String>(capacity = 1024)
    private val json = Json { ignoreUnknownKeys = true }
    private var publicJob: Job? = null
    private var privateJob: Job? = null

    val messages: Channel<String> get() = messageChannel

    fun startPublic(scope: CoroutineScope, topics: List<String>) {
        publicJob?.cancel()
        publicJob = scope.launch {
            connectWithReconnect(BybitEndpoints.wsPublicLinear(), topics, auth = false)
        }
    }

    fun startPrivate(scope: CoroutineScope, topics: List<String> = listOf("order", "execution", "position", "wallet")) {
        privateJob?.cancel()
        privateJob = scope.launch {
            connectWithReconnect(BybitEndpoints.wsPrivate(mode), topics, auth = true)
        }
    }

    fun stop() {
        publicJob?.cancel()
        privateJob?.cancel()
        publicJob = null
        privateJob = null
    }

    private suspend fun connectWithReconnect(url: String, topics: List<String>, auth: Boolean) {
        var consecutiveFailures = 0
        while (consecutiveFailures < MAX_RECONNECT_ATTEMPTS) {
            try {
                consecutiveFailures++
                logger.info { "Connecting to $url (attempt $consecutiveFailures)" }
                httpClient.webSocket(url) {
                    if (auth) {
                        val expires = System.currentTimeMillis() + 1000
                        val signature = BybitAuthSigner.signWs(secretKey, expires)
                        send("""{"op":"auth","args":["$apiKey",$expires,"$signature"]}""")

                        // Wait for auth response
                        val authFrame = incoming.receive()
                        if (authFrame is Frame.Text) {
                            val authText = authFrame.readText()
                            if (authText.contains("\"success\":false")) {
                                logger.error { "WebSocket auth failed: $authText" }
                                return@webSocket
                            }
                        }
                    }

                    // Subscribe per-topic so one invalid/deprecated topic can't make Bybit
                    // reject the whole batch, and so each ack/rejection is individually visible.
                    for (topic in topics) {
                        send("""{"op":"subscribe","args":["$topic"]}""")
                    }
                    logger.info { "Sent ${topics.size} subscribe request(s) to $url" }

                    // Reset failure count only after successful connection + auth + subscribe
                    consecutiveFailures = 0

                    val pingJob = launch {
                        while (isActive) {
                            delay(PING_INTERVAL_MS)
                            try {
                                send("""{"op":"ping"}""")
                            } catch (e: Exception) {
                                logger.warn { "Ping failed: ${e.message}" }
                                break
                            }
                        }
                    }

                    var received = 0L
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val text = frame.readText()
                            when {
                                text.contains("\"op\":\"pong\"") || text.contains("\"ret_msg\":\"pong\"") -> Unit // heartbeat
                                text.contains("\"op\":\"subscribe\"") -> {
                                    // Don't swallow: a success:false here (e.g. an invalid/deprecated
                                    // topic) is the difference between a live feed and silent zero data.
                                    val ack = runCatching { json.decodeFromString<WsFrame>(text) }.getOrNull()
                                    if (ack?.success == false) {
                                        logger.error { "Bybit subscribe REJECTED on $url: $text" }
                                    } else {
                                        logger.info { "Bybit subscribe ack on $url: $text" }
                                    }
                                }
                                else -> {
                                    if (received++ == 0L) logger.info { "First market-data frame received on $url" }
                                    messageChannel.send(text)
                                }
                            }
                        }
                    } finally {
                        pingJob.cancel()
                    }
                }
            } catch (e: Exception) {
                val backoff = min((1L shl (consecutiveFailures - 1)) * 1000, MAX_BACKOFF_MS)
                logger.warn { "WebSocket disconnected from $url, reconnecting in ${backoff}ms: ${e.message}" }
                delay(backoff)
            }
        }
        logger.error { "Exhausted $MAX_RECONNECT_ATTEMPTS reconnection attempts for $url" }
    }
}
