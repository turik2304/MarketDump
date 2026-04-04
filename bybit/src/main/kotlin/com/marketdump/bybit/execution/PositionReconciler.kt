package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.market.InstrumentRegistry
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}
private const val RECONCILE_INTERVAL_MS = 300_000L
private const val EMERGENCY_SL_PERCENT = 0.05

internal class PositionReconciler(
    private val restClient: BybitRestClient,
    private val accountState: PrivateAccountState,
    private val instrumentRegistry: InstrumentRegistry,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            reconcileOnce()
            while (true) {
                delay(RECONCILE_INTERVAL_MS)
                reconcileOnce()
                accountState.cleanupExpiredExits()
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
            val exchangeOrders = try { restClient.getOpenOrders() } catch (_: Exception) { null }
            val exchangeMap = exchangePositions.list
                .filter { (it.size.toDoubleOrNull() ?: 0.0) > 0 }
                .associateBy { "${it.symbol}_${it.side}" }

            // Sync missing positions from exchange → local
            for ((key, bybitPos) in exchangeMap) {
                val localPos = accountState.getOpenPositions().find { it.positionId == key }
                if (localPos == null) {
                    logger.warn { "Position $key on exchange but not locally — syncing" }
                    accountState.syncFromExchange(bybitPos)
                }

                // Emergency SL check — also verify via open orders
                val hasSlOrder = exchangeOrders?.list?.any {
                    it.symbol == bybitPos.symbol && it.stopLoss.isNotBlank() && it.stopLoss != "0"
                } == true
                if ((bybitPos.stopLoss.isBlank() || bybitPos.stopLoss == "0") && !hasSlOrder) {
                    logger.error { "Position $key has no stop-loss — setting emergency SL" }
                    try {
                        val entryPrice = bybitPos.entryPrice.toDoubleOrNull() ?: continue
                        val spec = instrumentRegistry.get(bybitPos.symbol)
                        val rawSl = if (BybitSide.isLong(bybitPos.side)) {
                            entryPrice * (1.0 - EMERGENCY_SL_PERCENT)
                        } else {
                            entryPrice * (1.0 + EMERGENCY_SL_PERCENT)
                        }
                        val roundedSl = spec?.roundPrice(rawSl) ?: rawSl
                        restClient.setTradingStop(
                            symbol = bybitPos.symbol,
                            stopLoss = roundedSl.toString(),
                            slTriggerBy = "MarkPrice",
                        )
                    } catch (e: Exception) {
                        logger.error(e) { "Failed to set emergency SL for $key" }
                    }
                }
            }

            // Remove stale local positions not on exchange
            accountState.removeStalePositions(exchangeMap.keys)

            logger.info { "Reconciliation complete: ${exchangeMap.size} exchange positions" }
        } catch (e: Exception) {
            logger.error(e) { "Position reconciliation failed" }
        }
    }
}
