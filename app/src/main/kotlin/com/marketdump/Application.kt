package com.marketdump

import com.marketdump.aianthropic.di.anthropicModule
import com.marketdump.aigoogle.di.geminiModule
import com.marketdump.aiopenai.di.openAiModule
import com.marketdump.app.AnalysisCycleWorker
import com.marketdump.app.HealthHttpServer
import com.marketdump.app.MarketEventPersistenceWorker
import com.marketdump.app.OutcomeReconciliationWorker
import com.marketdump.app.PipelineCoordinator
import com.marketdump.app.SelfCalibrationWorker
import com.marketdump.app.appModule
import com.marketdump.bybit.di.bybitModule
import com.marketdump.santiment.di.santimentModule
import com.marketdump.storage.di.storageModule
import com.marketdump.strategy.FallbackStateRegistry
import com.marketdump.strategy.di.strategyModule
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin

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

    Runtime.getRuntime().addShutdownHook(Thread {
        logger.info { "Shutdown signal received" }
        selfCalibrationWorker.stop()
        outcomeReconciliationWorker.stop()
        analysisCycleWorker.stop()
        persistenceWorker.stop()
        runBlocking { coordinator.stop() }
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
    } catch (e: Exception) {
        logger.error(e) { "Startup failed" }
        selfCalibrationWorker.stop()
        outcomeReconciliationWorker.stop()
        analysisCycleWorker.stop()
        persistenceWorker.stop()
        coordinator.stop()
        healthServer.stop()
        app.close()
        exitProcess(1)
    }

    logger.info { "MarketDump running — press Ctrl+C to stop" }

    // Block until interrupted
    Thread.currentThread().join()
}
