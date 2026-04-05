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

internal class MarketEventPersistenceWorker(
    private val eventBus: EventBus,
    private val repository: MarketEventRepository,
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

                try {
                    repository.saveAll(batch)
                } catch (e: Exception) {
                    logger.error(e) { "Failed to persist ${batch.size} events — dropping batch" }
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
