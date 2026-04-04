package com.marketdump.bybit

import com.marketdump.bybit.client.BybitWsClient
import com.marketdump.bybit.client.WsKlineMessage
import com.marketdump.bybit.client.WsLiquidationMessage
import com.marketdump.bybit.client.WsTickerMessage
import com.marketdump.bybit.market.PublicEventMapper
import com.marketdump.bybit.market.SubscriptionPlan
import com.marketdump.core.api.DataCollector
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger {}

internal class BybitCollectorImpl(
    private val wsClient: BybitWsClient,
) : DataCollector {

    override val source: DataSource = DataSource.BYBIT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 512)
    private var scope: CoroutineScope? = null
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun start() {
        scope = CoroutineScope(SupervisorJob())
        val s = scope!!

        wsClient.startPublic(s, SubscriptionPlan.publicTopics())

        s.launch {
            for (message in wsClient.messages) {
                try {
                    processMessage(message)
                } catch (e: Exception) {
                    logger.warn { "Failed to process WS message: ${e.message}" }
                }
            }
        }

        logger.info { "Bybit collector started" }
    }

    override suspend fun stop() {
        wsClient.stop()
        scope?.cancel()
        scope = null
        logger.info { "Bybit collector stopped" }
    }

    override fun events(): SharedFlow<MarketEvent> = _events.asSharedFlow()

    private suspend fun processMessage(raw: String) {
        val topic = extractTopic(raw) ?: return

        when {
            topic.startsWith("tickers.") -> {
                val msg = json.decodeFromString<WsTickerMessage>(raw)
                _events.emit(PublicEventMapper.tickerToPriceUpdate(msg.data, msg.ts))
                if (msg.data.fundingRate.isNotBlank()) {
                    _events.emit(PublicEventMapper.tickerToDerivativeMetric(msg.data, msg.ts))
                }
            }
            topic.startsWith("kline.") -> {
                val msg = json.decodeFromString<WsKlineMessage>(raw)
                for (kline in msg.data) {
                    val symbol = topic.substringAfterLast(".")
                    _events.emit(PublicEventMapper.klineToCandleUpdate(kline, symbol, msg.ts))
                }
            }
            topic.startsWith("liquidation.") -> {
                val msg = json.decodeFromString<WsLiquidationMessage>(raw)
                _events.emit(PublicEventMapper.liquidationToEvent(msg.data, msg.ts))
            }
        }
    }

    private fun extractTopic(raw: String): String? {
        val idx = raw.indexOf("\"topic\"")
        if (idx < 0) return null
        val start = raw.indexOf('"', idx + 7) + 1
        val end = raw.indexOf('"', start)
        if (start <= 0 || end <= start) return null
        return raw.substring(start, end)
    }
}
