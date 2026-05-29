package com.marketdump.bybit

import com.marketdump.bybit.client.BybitLinearTicker
import com.marketdump.bybit.client.BybitWsClient
import com.marketdump.bybit.client.WsFrame
import com.marketdump.bybit.client.WsKlineMessage
import com.marketdump.bybit.client.WsLiquidationMessage
import com.marketdump.bybit.client.WsTickerDeltaMessage
import com.marketdump.bybit.client.WsTickerMessage
import com.marketdump.bybit.client.WsPositionMessage
import com.marketdump.bybit.client.WsWalletMessage
import com.marketdump.bybit.client.WsExecutionMessage
import com.marketdump.bybit.execution.PositionReconciler
import com.marketdump.bybit.execution.PrivateAccountState
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.bybit.market.PublicEventMapper
import com.marketdump.bybit.market.SubscriptionPlan
import com.marketdump.bybit.market.TickerSnapshotCache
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

/**
 * Market data collector for Bybit exchange. Implements [DataCollector] from core.
 *
 * Connects to Bybit public WebSocket for real-time price, candle, liquidation, and derivative
 * data. Also starts private WebSocket for account state (positions, wallet, executions) and
 * periodic position reconciliation.
 *
 * Emits [MarketEvent.PriceUpdate], [MarketEvent.CandleUpdate], [MarketEvent.LiquidationEvent],
 * and [MarketEvent.DerivativeMetric] via [SharedFlow].
 *
 * Idempotent: calling [start] twice is a no-op.
 *
 * @see BybitTradeExecutorImpl for the execution counterpart
 */
internal class BybitCollectorImpl(
    private val wsClient: BybitWsClient,
    private val instrumentRegistry: InstrumentRegistry,
    private val accountState: PrivateAccountState,
    private val reconciler: PositionReconciler,
    private val subscriptionPlan: SubscriptionPlan,
) : DataCollector {

    override val source: DataSource = DataSource.BYBIT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 512)
    private var scope: CoroutineScope? = null
    // Strict, fail-fast decoding: unknown keys are dropped, but a missing/null/wrong-typed MODELED
    // field throws (no coerceInputValues) so schema drift surfaces instead of being silently coerced.
    private val json = Json { ignoreUnknownKeys = true }
    // Merges snapshot/delta ticker frames into a complete per-symbol ticker (Bybit v5 tickers stream).
    private val tickerCache = TickerSnapshotCache()

    override suspend fun start() {
        if (scope != null) return

        instrumentRegistry.load()

        scope = CoroutineScope(SupervisorJob())
        val s = scope!!

        wsClient.startPublic(s, subscriptionPlan.publicTopics())
        wsClient.startPrivate(s, subscriptionPlan.privateTopics)

        s.launch {
            for (message in wsClient.messages) {
                try {
                    processMessage(message)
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

    private suspend fun processMessage(raw: String) {
        val frame = try {
            json.decodeFromString<WsFrame>(raw)
        } catch (_: Exception) {
            return
        }
        val topic = frame.topic

        when {
            topic.startsWith("tickers.") -> {
                // Deltas may omit data.symbol; key the cache off the topic symbol.
                val symbol = topic.substringAfter("tickers.")
                if (frame.type == "snapshot") {
                    // Strict snapshot contract — a missing consumed field throws (caught below) and
                    // the frame is rejected rather than yielding a corrupt zero-filled ticker.
                    val msg = json.decodeFromString<WsTickerMessage>(raw)
                    val merged = tickerCache.putSnapshot(symbol, msg.data)
                    emitTicker(merged, msg.ts, priceRestated = true, derivRestated = true)
                } else {
                    // Delta carries only changed fields (null == unchanged); overlay onto the snapshot.
                    val msg = json.decodeFromString<WsTickerDeltaMessage>(raw)
                    val delta = msg.data
                    val merged = tickerCache.applyDelta(symbol, delta) ?: return
                    emitTicker(
                        merged,
                        msg.ts,
                        priceRestated = delta.lastPrice != null,
                        derivRestated = delta.fundingRate != null ||
                            delta.openInterest != null ||
                            delta.openInterestValue != null,
                    )
                }
            }
            topic.startsWith("kline.") -> {
                val msg = json.decodeFromString<WsKlineMessage>(raw)
                for (kline in msg.data) {
                    val symbol = topic.substringAfterLast(".")
                    _events.emit(PublicEventMapper.klineToCandleUpdate(kline, symbol, msg.ts))
                }
            }
            topic.startsWith("allLiquidation.") -> {
                val msg = json.decodeFromString<WsLiquidationMessage>(raw)
                for (liq in msg.data) {
                    _events.emit(PublicEventMapper.liquidationToEvent(liq, msg.ts))
                }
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
                msg.data.forEach { accountState.recordExecution(it) }
            }
        }
    }

    /**
     * Emit market events from a merged ticker. [priceRestated]/[derivRestated] gate emission to what
     * the frame actually carried: a snapshot restates everything; a delta only restates the fields it
     * included — so funding/OI-only deltas still produce a DerivativeMetric without spamming redundant
     * PriceUpdates, and a frame whose price is missing/zero is skipped.
     */
    private suspend fun emitTicker(ticker: BybitLinearTicker, ts: Long, priceRestated: Boolean, derivRestated: Boolean) {
        if (priceRestated) {
            val price = ticker.lastPrice.toDoubleOrNull()
            if (price != null && price > 0.0) {
                _events.emit(PublicEventMapper.tickerToPriceUpdate(ticker, ts))
            }
        }
        if (derivRestated && ticker.fundingRate.isNotBlank()) {
            _events.emit(PublicEventMapper.tickerToDerivativeMetric(ticker, ts))
        }
    }
}
