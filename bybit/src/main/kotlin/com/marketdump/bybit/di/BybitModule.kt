package com.marketdump.bybit.di

import com.marketdump.bybit.BybitCollectorImpl
import com.marketdump.bybit.BybitTradeExecutorImpl
import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.client.BybitWsClient
import com.marketdump.bybit.execution.PositionReconciler
import com.marketdump.bybit.execution.PrivateAccountState
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.bybit.market.SubscriptionPlan
import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.ApiKeys
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * Koin dependency injection module for Bybit exchange integration.
 *
 * Binds:
 * - [DataCollector] named "bybit" → [BybitCollectorImpl] (public WS market data)
 * - [TradeExecutor] named "bybit" → [BybitTradeExecutorImpl] (REST order execution)
 *
 * Reads API keys from [ApiKeys] and operating mode from [AppConfig.bybitMode].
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
        BybitRestClient(get(named("bybitHttp")), ApiKeys.BYBIT_API_KEY, ApiKeys.BYBIT_SECRET_KEY, config.bybitMode)
    }

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        BybitWsClient(get(named("bybitHttp")), config.bybitMode, ApiKeys.BYBIT_API_KEY, ApiKeys.BYBIT_SECRET_KEY)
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
}
