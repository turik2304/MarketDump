package com.marketdump.app

import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import io.ktor.client.HttpClient
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {

    single { AppConfig.DEFAULT }

    single<EventBus> { InMemoryEventBus() }

    single {
        val collectors = listOf(
            get<DataCollector>(named("santiment")),
            get<DataCollector>(named("bybit")),
        )
        val httpClients = listOf(
            get<HttpClient>(),
            get<HttpClient>(named("bybitHttp")),
        )
        PipelineCoordinator(collectors, get(), httpClients)
    }

    single { MarketEventPersistenceWorker(get(), get()) }

    single {
        AnalysisCycleWorker(
            config = get(),
            providers = getAll<AiAnalysisProvider>(),
            decisionEngine = get(),
            tradeExecutor = get<TradeExecutor>(named("bybit")),
            riskManager = get(),
            marketEventRepo = get(),
            analysisResultRepo = get(),
            decisionRepo = get(),
            nonActionRepo = get(),
            aiCallAuditRepo = get(),
        )
    }

    single {
        OutcomeReconciliationWorker(
            config = get(),
            tradeExecutor = get<TradeExecutor>(named("bybit")),
            decisionRepo = get(),
            decisionOutcomeRepo = get(),
            marketEventRepo = get(),
            riskManager = get(),
        )
    }

    single {
        SelfCalibrationWorker(
            config = get(),
            outcomeRepo = get(),
            decisionRepo = get(),
            analysisResultRepo = get(),
            modelPerformanceRepo = get(),
            signalCalibrationRepo = get(),
        )
    }
}
