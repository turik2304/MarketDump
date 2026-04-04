package com.marketdump.santiment.di

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.santiment.SantimentCollectorImpl
import com.marketdump.santiment.client.CircuitBreaker
import com.marketdump.santiment.client.SantimentGraphQlClient
import com.marketdump.santiment.metric.MetricCache
import com.marketdump.santiment.metric.MetricPoller
import com.marketdump.santiment.metric.StatisticsCalculator
import com.marketdump.santiment.signal.CompositeSignalDetector
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module

val santimentModule = module {

    single {
        HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
    }

    single { CircuitBreaker() }

    single {
        val apiKey: String = getProperty("SANTIMENT_API_KEY", "")
        SantimentGraphQlClient(get(), get(), apiKey)
    }

    single { MetricCache() }

    single { StatisticsCalculator() }

    single {
        val calibrationRepo: SignalCalibrationRepository? = getOrNull()
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        CompositeSignalDetector(get(), calibrationRepo, config)
    }

    single {
        SantimentCollectorImpl(signalDetector = get())
    }

    single {
        val collector = get<SantimentCollectorImpl>()
        MetricPoller(get(), get()) { slug, metrics, isStale ->
            collector.onMetricsReceived(slug, metrics, isStale)
        }
    }

    single<DataCollector>(named("santiment")) {
        val collector = get<SantimentCollectorImpl>()
        val poller = get<MetricPoller>()
        collector.attachPoller(poller)
        collector
    }
}
