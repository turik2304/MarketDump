package com.marketdump

import com.marketdump.aianthropic.di.anthropicModule
import com.marketdump.aigoogle.di.geminiModule
import com.marketdump.aiopenai.di.openAiModule
import com.marketdump.app.AnalysisCycleWorker
import com.marketdump.app.HealthHttpServer
import com.marketdump.app.MarketEventPersistenceWorker
import com.marketdump.app.NonActionScoringWorker
import com.marketdump.app.OutcomeReconciliationWorker
import com.marketdump.app.PipelineCoordinator
import com.marketdump.app.SelfCalibrationWorker
import com.marketdump.app.TelemetryRetentionWorker
import com.marketdump.app.WorkerLivenessWatchdog
import com.marketdump.app.appModule
import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.bybit.di.bybitModule
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.santiment.di.santimentModule
import com.marketdump.storage.di.storageModule
import com.marketdump.strategy.FallbackStateRegistry
import com.marketdump.strategy.di.strategyModule
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.startKoin
import org.koin.core.qualifier.named

private val logger = KotlinLogging.logger {}

fun main() = runBlocking {
    logger.info { "Starting MarketDump" }

    val app = startKoin {
        modules(
            storageModule,
            strategyModule,
            appModule,
            santimentModule,
            bybitModule,
            anthropicModule,
            openAiModule,
            geminiModule,
        )
    }

    // Restore durable fallback state BEFORE any worker that might gate on it.
    val fallbackRegistry = app.koin.get<FallbackStateRegistry>()
    try {
        fallbackRegistry.loadFromDb()
    } catch (e: Exception) {
        logger.error(e) { "Failed to restore fallback states from DB — aborting startup" }
        app.close()
        exitProcess(1)
    }

    val healthServer = app.koin.get<HealthHttpServer>()
    val coordinator = app.koin.get<PipelineCoordinator>()
    val persistenceWorker = app.koin.get<MarketEventPersistenceWorker>()
    val analysisCycleWorker = app.koin.get<AnalysisCycleWorker>()
    val outcomeReconciliationWorker = app.koin.get<OutcomeReconciliationWorker>()
    val selfCalibrationWorker = app.koin.get<SelfCalibrationWorker>()
    val telemetryRetentionWorker = app.koin.get<TelemetryRetentionWorker>()
    val nonActionScoringWorker = app.koin.get<NonActionScoringWorker>()
    val telemetryLogger = app.koin.get<TelemetryEventLogger>()
    val telemetryScope = app.koin.get<CoroutineScope>(named("telemetryScope"))
    val workerLivenessWatchdog = app.koin.get<WorkerLivenessWatchdog>()

    Runtime.getRuntime().addShutdownHook(Thread {
        logger.info { "Shutdown signal received" }
        telemetryLogger.event(
            eventType = EventType.APP_SHUTDOWN_REQUESTED,
            severity = Severity.INFO,
            message = "Application shutdown initiated",
        )
        // Loop 20: stop the watchdog FIRST so an intentional shutdown's worker cancellations can't trip it.
        workerLivenessWatchdog.stop()
        telemetryRetentionWorker.stop()
        nonActionScoringWorker.stop()
        selfCalibrationWorker.stop()
        outcomeReconciliationWorker.stop()
        analysisCycleWorker.stop()
        persistenceWorker.stop()
        runBlocking { coordinator.stop() }
        // Drain telemetry writes BEFORE health server stops, so any final WARN/ERROR
        // events from worker shutdown land in the DB (codex review fix #5).
        runBlocking {
            withTimeoutOrNull(5.seconds) {
                telemetryScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
        // Health server stops last so oncall visibility survives worker shutdown
        healthServer.stop()
        app.close()
        logger.info { "MarketDump stopped" }
    })

    try {
        // Start health server FIRST so oncall can see startup failures mid-boot
        healthServer.start()
        persistenceWorker.start()
        coordinator.start()
        analysisCycleWorker.start()
        outcomeReconciliationWorker.start()
        selfCalibrationWorker.start()
        nonActionScoringWorker.start()
        telemetryRetentionWorker.start()
        // Loop 20: watchdog LAST — only after every worker has recorded its start heartbeat, so it never
        // trips during boot. It self-heals a silent worker death via exitProcess → container restart.
        workerLivenessWatchdog.start()
    } catch (e: Exception) {
        logger.error(e) { "Startup failed" }
        workerLivenessWatchdog.stop()
        telemetryRetentionWorker.stop()
        nonActionScoringWorker.stop()
        selfCalibrationWorker.stop()
        outcomeReconciliationWorker.stop()
        analysisCycleWorker.stop()
        persistenceWorker.stop()
        coordinator.stop()
        healthServer.stop()
        app.close()
        exitProcess(1)
    }

    telemetryLogger.event(
        eventType = EventType.APP_STARTED,
        severity = Severity.INFO,
        message = "MarketDump running",
        attrs = mapOf(
            "operatingPhase" to app.koin.get<com.marketdump.core.config.AppConfig>().operatingPhase.name,
            "tradingMode" to app.koin.get<com.marketdump.core.config.AppConfig>().tradingMode.name,
        ),
    )
    logger.info { "MarketDump running — press Ctrl+C to stop" }

    // Block until interrupted
    Thread.currentThread().join()
}
