package com.marketdump.app

import com.marketdump.core.api.EventBus
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.model.MarketEvent
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

/**
 * Subscribes to [EventBus] and persists incoming [MarketEvent]s to the database
 * via [MarketEventRepository] in buffered batches.
 *
 * Batching: collects up to 100 events or waits 200ms between flushes.
 * Retry: 3 attempts with linear backoff (1s, 2s, 3s) for transient DB failures.
 * On persistent failure: logs error and drops the batch — collectors continue unaffected.
 */
internal class MarketEventPersistenceWorker(
    private val eventBus: EventBus,
    private val repository: MarketEventRepository,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val buffer = Channel<MarketEvent>(capacity = 512)

    fun start() {
        // Collect from EventBus into buffer
        scope.launch {
            eventBus.events().collect { event ->
                buffer.send(event)
            }
        }

        // Flush buffer in batches
        scope.launch {
            val batch = mutableListOf<MarketEvent>()
            while (isActive) {
                // Drain available events (non-blocking)
                val first = buffer.receiveCatching().getOrNull() ?: continue
                batch.add(first)
                while (batch.size < 100) {
                    val next = buffer.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }

                heartbeat?.recordAttempt(HealthWorkerNames.MARKET_EVENT_PERSISTENCE)
                var saved = false
                for (attempt in 1..3) {
                    try {
                        repository.saveAll(batch)
                        saved = true
                        break
                    } catch (e: Exception) {
                        logger.warn(e) { "Persist attempt $attempt/3 failed for ${batch.size} events" }
                        if (attempt < 3) delay(1000L * attempt)
                    }
                }
                if (saved) {
                    heartbeat?.recordSuccess(HealthWorkerNames.MARKET_EVENT_PERSISTENCE)
                } else {
                    heartbeat?.recordFailure(
                        HealthWorkerNames.MARKET_EVENT_PERSISTENCE,
                        RuntimeException("drop after 3 attempts (${batch.size} events)"),
                    )
                    logger.error { "Dropping ${batch.size} events after 3 failed attempts" }
                }
                batch.clear()

                // Small delay to allow batching under high volume
                delay(200)
            }
        }

        logger.info { "MarketEvent persistence worker started" }
    }

    fun stop() {
        scope.cancel()
        buffer.close()
        logger.info { "MarketEvent persistence worker stopped" }
    }
}
