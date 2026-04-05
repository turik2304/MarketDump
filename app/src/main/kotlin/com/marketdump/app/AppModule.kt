package com.marketdump.app

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import com.marketdump.core.api.MarketEventRepository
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
}
