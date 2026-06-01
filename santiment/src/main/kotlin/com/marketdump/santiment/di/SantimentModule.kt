package com.marketdump.santiment.di

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.ApiKeys
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.santiment.SantimentCollectorImpl
import com.marketdump.santiment.client.CircuitBreaker
import com.marketdump.santiment.client.InMemorySantimentQuotaState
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

    // --- Santiment quota state (header-driven, in-memory) ---
    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        InMemorySantimentQuotaState(config)
    }
    single<SantimentQuotaState> { get<InMemorySantimentQuotaState>() }

    single {
        SantimentGraphQlClient(
            httpClient = get(),
            circuitBreaker = get(),
            apiKey = ApiKeys.SANTIMENT_API_KEY,
            quotaState = get<InMemorySantimentQuotaState>(),
            telemetry = getOrNull<TelemetryEmitter>(named("santimentTelemetry")),
        )
    }

    single { MetricCache() }

    single { StatisticsCalculator() }

    single {
        val calibrationRepo: SignalCalibrationRepository? = getOrNull()
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        CompositeSignalDetector(get(), calibrationRepo, config)
    }

    single {
        SantimentCollectorImpl(
            signalDetector = get(),
            tradingUniverse = getOrNull<TradingUniverse>() ?: StaticTradingUniverse,
            telemetry = getOrNull<TelemetryEmitter>(named("santimentTelemetry")),
            quotaState = get<SantimentQuotaState>(),
        )
    }

    single {
        val collector = get<SantimentCollectorImpl>()
        MetricPoller(
            client = get(),
            cache = get(),
            tradingUniverse = getOrNull<TradingUniverse>() ?: StaticTradingUniverse,
            quotaState = get<SantimentQuotaState>(),
        ) { slug, metrics, isStale, pollCadenceMs ->
            collector.onMetricsReceived(slug, metrics, isStale, pollCadenceMs)
        }
    }

    single<DataCollector>(named("santiment")) {
        val collector = get<SantimentCollectorImpl>()
        val poller = get<MetricPoller>()
        collector.attachPoller(poller)
        collector
    }
}
