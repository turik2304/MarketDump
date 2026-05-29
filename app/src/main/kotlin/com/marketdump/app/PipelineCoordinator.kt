package com.marketdump.app

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

internal class PipelineCoordinator(
    private val collectors: List<DataCollector>,
    private val eventBus: EventBus,
    private val httpClients: List<HttpClient>,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val forwardingJobs = mutableListOf<Job>()

    suspend fun start() {
        logger.info { "Starting pipeline with ${collectors.size} collector(s)" }

        var started = 0
        for (collector in collectors) {
            // Attach the forwarding subscription to the collector's SharedFlow BEFORE start():
            // a collector that emits immediately on start (e.g. Bybit's WS on connect) would
            // otherwise drop early events to a flow with no subscriber. onSubscription fires
            // once the subscriber is registered, so we await it before starting.
            val subscribed = CompletableDeferred<Unit>()
            val job = scope.launch {
                collector.events()
                    .onSubscription { subscribed.complete(Unit) }
                    .collect { event -> eventBus.publish(event) }
            }
            forwardingJobs.add(job)

            try {
                subscribed.await()
                collector.start()
                started++
                logger.info { "Collector ${collector.source} started" }
            } catch (e: Exception) {
                logger.error(e) { "Failed to start collector ${collector.source}" }
            }
        }

        if (started == 0) {
            scope.cancel()
            error("No collectors started — aborting pipeline")
        }

        if (started < collectors.size) {
            logger.warn { "DEGRADED MODE: $started/${collectors.size} collectors started — some data sources unavailable" }
        }

        logger.info { "Pipeline running ($started/${collectors.size} collectors)" }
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

        for (client in httpClients) {
            try {
                client.close()
            } catch (e: Exception) {
                logger.warn(e) { "Failed to close HttpClient" }
            }
        }

        logger.info { "Pipeline stopped" }
    }
}
