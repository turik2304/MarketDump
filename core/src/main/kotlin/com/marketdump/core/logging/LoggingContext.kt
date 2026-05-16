package com.marketdump.core.logging

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import org.slf4j.MDC

/**
 * Shared MDC key catalog + coroutine-safe context helper (Phase 3c-telemetry).
 *
 * Wraps [MDCContext] from `kotlinx-coroutines-slf4j` so that MDC keys set at a
 * worker boundary propagate across `coroutineScope { launch { ... } }`,
 * `async { ... }.await()`, and `withContext` switches — but only when the child
 * coroutine inherits the calling coroutine's context. Children launched on an
 * unrelated `CoroutineScope` field still need an explicit `MDCContext()`.
 *
 * Logback consumes MDC via `%mdc` in the console pattern and the logstash
 * encoder's automatic MDC inclusion in JSON output.
 */
object LoggingContext {

    const val SERVICE = "service"
    const val ENV = "env"
    const val WORKER = "worker"
    const val CYCLE_ID = "cycleId"
    const val SYMBOL = "symbol"
    const val DECISION_ID = "decisionId"
    const val PROVIDER = "provider"
    const val MODEL_ID = "modelId"
    const val AI_CALL_ID = "aiCallId"
    const val FALLBACK_TRIGGER = "fallbackTrigger"
    const val FALLBACK_MODE = "fallbackMode"
    const val ORDER_ID = "orderId"
    const val ORDER_LINK_ID = "orderLinkId"
    const val DATA_SOURCE = "dataSource"
    const val EVENT_TYPE = "eventType"
    const val TRADING_MODE = "tradingMode"
    const val OPERATING_PHASE = "operatingPhase"

    /**
     * Run [block] with the current MDC merged with [pairs]. Null values are dropped.
     *
     * Merging (not replacing) means nested calls accumulate keys; on scope exit
     * `MDCContext` restores the prior map per the upstream contract.
     */
    suspend inline fun <T> withContext(
        vararg pairs: Pair<String, String?>,
        crossinline block: suspend CoroutineScope.() -> T,
    ): T {
        val current = MDC.getCopyOfContextMap().orEmpty()
        val merged = current + pairs.mapNotNull { (k, v) -> v?.let { k to it } }
        return withContext(MDCContext(merged)) { block() }
    }
}
