package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.core.model.Position
import com.marketdump.core.model.SignalDirection
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}
private const val RECONCILE_INTERVAL_MS = 300_000L // 5 minutes

internal class PositionReconciler(
    private val restClient: BybitRestClient,
    private val accountState: PrivateAccountState,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            reconcileOnce()
            while (true) {
                delay(RECONCILE_INTERVAL_MS)
                reconcileOnce()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun reconcileOnce() {
        try {
            val exchangePositions = restClient.getPositions()
            val exchangeOrders = restClient.getOpenOrders()

            val wsPositions = accountState.getOpenPositions()
            val exchangeMap = exchangePositions.list
                .filter { it.size.toDoubleOrNull()?.let { s -> s > 0 } == true }
                .associateBy { "${it.symbol}_${it.side}" }

            for ((key, bybitPos) in exchangeMap) {
                val wsPos = wsPositions.find { it.positionId == key }
                if (wsPos == null) {
                    logger.warn { "Position $key exists on exchange but not in WS state — syncing" }
                    accountState.syncFromExchange(bybitPos)
                }

                if (bybitPos.stopLoss.isBlank() || bybitPos.stopLoss == "0") {
                    logger.error { "Position $key has no stop-loss — setting emergency SL" }
                    try {
                        val entryPrice = bybitPos.entryPrice.toDoubleOrNull() ?: continue
                        val emergencySl = if (com.marketdump.bybit.client.BybitSide.isLong(bybitPos.side)) entryPrice * 0.95 else entryPrice * 1.05
                        restClient.setTradingStop(
                            symbol = bybitPos.symbol,
                            stopLoss = emergencySl.toString(),
                            slTriggerBy = "MarkPrice",
                        )
                    } catch (e: Exception) {
                        logger.error(e) { "Failed to set emergency SL for $key" }
                    }
                }
            }

            logger.info { "Reconciliation complete: ${exchangeMap.size} positions on exchange" }
        } catch (e: Exception) {
            logger.error(e) { "Position reconciliation failed" }
        }
    }
}
