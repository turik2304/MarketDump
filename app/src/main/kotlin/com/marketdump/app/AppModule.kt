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

    // Stub AI providers for pipeline validation (replaced by real providers later)
    single<AiAnalysisProvider>(named("stub-trend")) {
        StubAiAnalysisProvider("stub-trend", "stub-trend-v1", StubStrategy.TREND_FOLLOWER)
    }
    single<AiAnalysisProvider>(named("stub-contrarian")) {
        StubAiAnalysisProvider("stub-contrarian", "stub-contrarian-v1", StubStrategy.CONTRARIAN)
    }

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
}
