package com.marketdump

import com.marketdump.app.PipelineCoordinator
import com.marketdump.app.appModule
import com.marketdump.bybit.di.bybitModule
import com.marketdump.santiment.di.santimentModule
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin

private val logger = KotlinLogging.logger {}

fun main() = runBlocking {
    logger.info { "Starting MarketDump" }

    val app = startKoin {
        modules(appModule, santimentModule, bybitModule)
    }

    val coordinator = app.koin.get<PipelineCoordinator>()

    Runtime.getRuntime().addShutdownHook(Thread {
        logger.info { "Shutdown signal received" }
        runBlocking { coordinator.stop() }
        app.close()
        logger.info { "MarketDump stopped" }
    })

    try {
        coordinator.start()
    } catch (e: Exception) {
        logger.error(e) { "Pipeline startup failed" }
        coordinator.stop()
        app.close()
        exitProcess(1)
    }

    logger.info { "MarketDump running — press Ctrl+C to stop" }

    // Block until interrupted
    Thread.currentThread().join()
}
