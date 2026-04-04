package com.marketdump.app

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

internal class PipelineCoordinator(
    private val collectors: List<DataCollector>,
    private val eventBus: EventBus,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val forwardingJobs = mutableListOf<Job>()

    suspend fun start() {
        logger.info { "Starting pipeline with ${collectors.size} collector(s)" }

        for (collector in collectors) {
            val job = scope.launch {
                collector.events().collect { event ->
                    eventBus.publish(event)
                }
            }
            forwardingJobs.add(job)

            try {
                collector.start()
                logger.info { "Collector ${collector.source} started" }
            } catch (e: Exception) {
                logger.error(e) { "Failed to start collector ${collector.source}" }
            }
        }

        logger.info { "Pipeline running" }
    }

    suspend fun stop() {
        logger.info { "Stopping pipeline" }

        forwardingJobs.forEach { it.cancel() }
        forwardingJobs.clear()

        for (collector in collectors) {
            try {
                collector.stop()
                logger.info { "Collector ${collector.source} stopped" }
            } catch (e: Exception) {
                logger.error(e) { "Failed to stop collector ${collector.source}" }
            }
        }

        scope.cancel()
        logger.info { "Pipeline stopped" }
    }
}
