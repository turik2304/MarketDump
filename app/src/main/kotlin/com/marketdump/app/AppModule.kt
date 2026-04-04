package com.marketdump.app

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import com.marketdump.core.config.AppConfig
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
        PipelineCoordinator(collectors, get())
    }
}
