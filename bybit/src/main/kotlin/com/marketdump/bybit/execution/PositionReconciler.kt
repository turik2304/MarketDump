package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitSide
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.coroutines.rethrowIfCancellation
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.health.WorkerHeartbeat
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}
private const val RECONCILE_INTERVAL_MS = 300_000L
private const val EMERGENCY_SL_PERCENT = 0.05
private const val RECONCILIATION_FAILED_EVENT = "POSITION_RECONCILIATION_FAILED"

/**
 * Periodic position reconciliation between local state and Bybit exchange.
 *
 * Runs every 5 minutes (+ once at startup) to:
 * 1. Sync exchange positions missing from local [PrivateAccountState]
 * 2. Remove stale local positions no longer on exchange
 * 3. Set emergency stop-loss on any position without one (5% from entry, rounded via [InstrumentRegistry])
 * 4. Verify SL orders exist via open-order check
 *
 * This is a production safety feature. For Phase 1 paper trading, the REST fallbacks
 * in [BybitTradeExecutorImpl] handle the critical case. Consider deferring periodic
 * reconciliation until live trading.
 */
internal class PositionReconciler(
    private val restClient: BybitRestClient,
    private val accountState: PrivateAccountState,
    private val instrumentRegistry: InstrumentRegistry,
    private val heartbeat: WorkerHeartbeat? = null,
    private val telemetry: TelemetryEmitter? = null,
) {
    private var job: Job? = null
    // Set by stop() so the completion handler can tell an intentional stop from an unexpected death.
    // scope.isActive can't speak for us: the reconciler runs as a child of the COLLECTOR's scope, and
    // BybitCollectorImpl.stop() calls reconciler.stop() BEFORE cancelling that scope (so it's still active).
    private val stopping = AtomicBoolean(false)

    fun start(scope: CoroutineScope) {
        // Loop 20: a start heartbeat + a supervision boundary so a silent loop death surfaces. The app-side
        // watchdog reads this heartbeat; launchMonitoredJob lives in :app, so the guard is inlined here.
        stopping.set(false)
        heartbeat?.recordStarted(HealthWorkerNames.POSITION_RECONCILER)
        val j = scope.launch(CoroutineName(HealthWorkerNames.POSITION_RECONCILER)) {
            reconcileOnce()
            while (isActive) {
                delay(RECONCILE_INTERVAL_MS)
                reconcileOnce()
            }
        }
        j.invokeOnCompletion { cause ->
            // Same classification as :app launchMonitoredJob (which can't be referenced from :bybit): a
            // cancellation is intentional only when WE asked to stop ([stopping]) or the whole scope is torn
            // down (scope.isActive == false). A null return, or a cancellation while we're still running,
            // means the loop died unexpectedly (Codex P0) → record a failure so the watchdog + /workerz see it.
            val intentionalShutdown = cause is CancellationException && (stopping.get() || !scope.isActive)
            if (intentionalShutdown) {
                logger.info { "Position reconciler loop stopped (reason=cancelled)" }
            } else {
                heartbeat?.recordFailure(
                    HealthWorkerNames.POSITION_RECONCILER,
                    cause ?: IllegalStateException("position reconciler loop returned unexpectedly"),
                )
                logger.error(cause) {
                    "Position reconciler loop TERMINATED unexpectedly " +
                        "(reason=${if (cause == null) "normal" else "cancelled-unexpected/fatal"}) — supervision boundary"
                }
            }
        }
        job = j
    }

    fun stop() {
        stopping.set(true) // mark intentional BEFORE cancelling so the completion handler doesn't false-fatal
        job?.cancel()
        job = null
    }

    suspend fun reconcileOnce() {
        heartbeat?.recordAttempt(HealthWorkerNames.POSITION_RECONCILER)
        runSuspendCatching {
            val exchangePositions = restClient.getPositions()
            val exchangeOrders = runSuspendCatching { restClient.getOpenOrders() }
                .getOrElse { e ->
                    logger.warn(e) { "getOpenOrders failed; skipping SL-order cross-check this cycle" }
                    null
                }
            val exchangeMap = exchangePositions.list
                .filter { (it.size.toDoubleOrNull() ?: 0.0) > 0 }
                .associateBy { "${it.symbol}_${it.side}" }

            // Sync missing positions from exchange → local
            for ((key, bybitPos) in exchangeMap) {
                // size>0 positions always carry a Buy/Sell side; an empty side here is Bybit
                // contract drift. Skip to avoid BybitSide.toDirection throwing and isLong("")
                // silently mis-signing the emergency stop-loss.
                if (bybitPos.side.isBlank()) {
                    logger.warn { "Skipping exchange position $key: size>0 but empty side (Bybit contract drift)" }
                    continue
                }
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
                        rethrowIfCancellation(e) // try/catch kept (the block has a non-local `continue`); just don't swallow cancellation
                        telemetry?.event(
                            eventType = RECONCILIATION_FAILED_EVENT,
                            severity = Severity.ERROR,
                            message = "Failed to set emergency SL for $key",
                            attrs = mapOf(
                                "stage" to "emergency_sl",
                                "symbol" to bybitPos.symbol,
                                "exceptionClass" to (e::class.simpleName ?: "Unknown"),
                            ),
                            throwable = e,
                        )
                        logger.error(e) { "Failed to set emergency SL for $key" }
                    }
                }
            }

            // Remove stale local positions not on exchange
            accountState.removeStalePositions(exchangeMap.keys)

            logger.info { "Reconciliation complete: ${exchangeMap.size} exchange positions" }
            heartbeat?.recordSuccess(HealthWorkerNames.POSITION_RECONCILER)
        }.onFailure { e ->
            heartbeat?.recordFailure(HealthWorkerNames.POSITION_RECONCILER, e)
            telemetry?.event(
                eventType = RECONCILIATION_FAILED_EVENT,
                severity = Severity.WARN,
                message = "Position reconciliation failed",
                attrs = mapOf(
                    "stage" to "reconcile",
                    "exceptionClass" to (e::class.simpleName ?: "Unknown"),
                ),
                throwable = e,
            )
            logger.error(e) { "Position reconciliation failed" }
        }
    }
}
