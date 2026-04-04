package com.marketdump.bybit

import com.marketdump.bybit.client.BybitWsClient
import com.marketdump.bybit.client.WsFrame
import com.marketdump.bybit.client.WsKlineMessage
import com.marketdump.bybit.client.WsLiquidationMessage
import com.marketdump.bybit.client.WsTickerMessage
import com.marketdump.bybit.client.WsPositionMessage
import com.marketdump.bybit.client.WsWalletMessage
import com.marketdump.bybit.client.WsExecutionMessage
import com.marketdump.bybit.client.WsOrderMessage
import com.marketdump.bybit.execution.ExitStrategyPlanner
import com.marketdump.bybit.execution.PositionReconciler
import com.marketdump.bybit.execution.PrivateAccountState
import com.marketdump.bybit.market.InstrumentRegistry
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
    private val instrumentRegistry: InstrumentRegistry,
    private val accountState: PrivateAccountState,
    private val reconciler: PositionReconciler,
    private val exitPlanner: ExitStrategyPlanner,
) : DataCollector {

    override val source: DataSource = DataSource.BYBIT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 512)
    private var scope: CoroutineScope? = null
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun start() {
        if (scope != null) return // Idempotent

        instrumentRegistry.load()

        scope = CoroutineScope(SupervisorJob())
        val s = scope!!

        wsClient.startPublic(s, SubscriptionPlan.publicTopics())
        wsClient.startPrivate(s, SubscriptionPlan.privateTopics)

        s.launch {
            for (message in wsClient.messages) {
                try {
                    processMessage(message, s)
                } catch (e: Exception) {
                    logger.warn { "Failed to process WS message: ${e.message}" }
                }
            }
        }

        reconciler.start(s)
        logger.info { "Bybit collector started" }
    }

    override suspend fun stop() {
        reconciler.stop()
        wsClient.stop()
        scope?.cancel()
        scope = null
        logger.info { "Bybit collector stopped" }
    }

    override fun events(): SharedFlow<MarketEvent> = _events.asSharedFlow()

    private suspend fun processMessage(raw: String, scope: CoroutineScope) {
        // Parse topic from frame
        val frame = try {
            json.decodeFromString<WsFrame>(raw)
        } catch (_: Exception) {
            return
        }
        val topic = frame.topic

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
            topic == "position" -> {
                val msg = json.decodeFromString<WsPositionMessage>(raw)
                msg.data.forEach { accountState.updatePosition(it) }
            }
            topic == "wallet" -> {
                val msg = json.decodeFromString<WsWalletMessage>(raw)
                msg.data.forEach { accountState.updateWallet(it) }
            }
            topic == "execution" -> {
                val msg = json.decodeFromString<WsExecutionMessage>(raw)
                msg.data.forEach { exec ->
                    accountState.recordExecution(exec)
                }
            }
            topic == "order" -> {
                val msg = json.decodeFromString<WsOrderMessage>(raw)
                for (order in msg.data) {
                    // Trigger pending exit plan on full fill
                    if (order.orderStatus == "Filled" && order.orderLinkId.isNotBlank()) {
                        val plan = accountState.consumePendingExit(order.orderLinkId)
                        if (plan != null) {
                            scope.launch {
                                exitPlanner.applyPartialExit(
                                    plan.symbol, plan.totalQty, plan.entryPrice,
                                    plan.targetPrice, plan.stopLossPrice,
                                )
                            }
                        }
                    }
                    // Remove pending exit on reject/cancel
                    if (order.orderStatus in listOf("Cancelled", "Rejected") && order.orderLinkId.isNotBlank()) {
                        accountState.consumePendingExit(order.orderLinkId)
                    }
                }
            }
        }
    }
}
