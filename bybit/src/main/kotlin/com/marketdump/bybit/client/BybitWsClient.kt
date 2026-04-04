package com.marketdump.bybit.client

import com.marketdump.core.model.BybitMode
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

internal class BybitWsClient(
    private val httpClient: HttpClient,
    private val mode: BybitMode,
    private val apiKey: String,
    private val secretKey: String,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val messageChannel = Channel<String>(Channel.BUFFERED)
    private var publicJob: Job? = null
    private var privateJob: Job? = null
    private val publicTopics = mutableListOf<String>()
    private val privateTopics = mutableListOf<String>()

    val messages: Channel<String> get() = messageChannel

    fun startPublic(scope: CoroutineScope, topics: List<String>) {
        publicTopics.clear()
        publicTopics.addAll(topics)
        publicJob = scope.launch {
            connectWithReconnect(BybitEndpoints.wsPublicLinear(), topics, auth = false)
        }
    }

    fun startPrivate(scope: CoroutineScope, topics: List<String> = listOf("order", "execution", "position", "wallet")) {
        privateTopics.clear()
        privateTopics.addAll(topics)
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
        var attempt = 0
        while (attempt < MAX_RECONNECT_ATTEMPTS) {
            try {
                attempt++
                logger.info { "Connecting to $url (attempt $attempt)" }
                httpClient.webSocket(url) {
                    attempt = 0

                    if (auth) {
                        val expires = System.currentTimeMillis() + 1000
                        val signature = BybitAuthSigner.signWs(apiKey, secretKey, expires)
                        send("""{"op":"auth","args":["$apiKey",$expires,"$signature"]}""")
                    }

                    val subscribeMsg = """{"op":"subscribe","args":[${topics.joinToString(",") { "\"$it\"" }}]}"""
                    send(subscribeMsg)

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

                    try {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val text = frame.readText()
                                if (!text.contains("\"pong\"") && !text.contains("\"op\":\"subscribe\"")) {
                                    messageChannel.send(text)
                                }
                            }
                        }
                    } finally {
                        pingJob.cancel()
                    }
                }
            } catch (e: Exception) {
                val backoff = min((1L shl (attempt - 1)) * 1000, MAX_BACKOFF_MS)
                logger.warn { "WebSocket disconnected from $url, reconnecting in ${backoff}ms: ${e.message}" }
                delay(backoff)
            }
        }
        logger.error { "Exhausted $MAX_RECONNECT_ATTEMPTS reconnection attempts for $url" }
    }
}
