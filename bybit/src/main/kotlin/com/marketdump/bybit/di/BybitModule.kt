package com.marketdump.bybit.di

import com.marketdump.bybit.BybitCollectorImpl
import com.marketdump.bybit.BybitTradeExecutorImpl
import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitWsClient
import com.marketdump.bybit.execution.PositionReconciler
import com.marketdump.bybit.execution.PrivateAccountState
import com.marketdump.bybit.market.BybitKlineProvider
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.bybit.market.SubscriptionPlan
import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.ApiKeys
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.config.StaticTradingUniverse
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module

private val moduleLogger = KotlinLogging.logger {}

/**
 * Koin dependency injection module for Bybit exchange integration.
 *
 * Binds:
 * - [DataCollector] named "bybit" → [BybitCollectorImpl] (public WS market data)
 * - [TradeExecutor] named "bybit" → [BybitTradeExecutorImpl] (REST order execution)
 *
 * Selects the Bybit API credential pair from [AppConfig.bybitMode] via [ApiKeys.bybitCredentials]
 * — the single source of truth for both endpoint and keys. `tradingMode` is NOT a safety gate.
 */
val bybitModule = module {

    single(named("bybitHttp")) {
        HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            install(WebSockets)
        }
    }

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        val credentials = ApiKeys.bybitCredentials(config.bybitMode)
        moduleLogger.info { "Bybit credentials resolved: mode=${credentials.mode}, source=${credentials.source}" }
        credentials
    }

    single {
        BybitRestClient(get(named("bybitHttp")), get())
    }

    single {
        BybitWsClient(get(named("bybitHttp")), get())
    }

    single { InstrumentRegistry(get()) }

    single { PrivateAccountState() }

    single { PositionReconciler(get(), get(), get()) }

    single {
        SubscriptionPlan(getOrNull<TradingUniverse>() ?: StaticTradingUniverse)
    }

    single { BybitCollectorImpl(get(), get(), get(), get(), get()) }

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        BybitTradeExecutorImpl(get(), get(), config)
    }

    single<DataCollector>(named("bybit")) { get<BybitCollectorImpl>() }

    single<TradeExecutor>(named("bybit")) { get<BybitTradeExecutorImpl>() }

    single<KlineProvider>(named("bybit")) { BybitKlineProvider(get()) }
}
