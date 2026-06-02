package com.marketdump.strategy.di

import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.strategy.AssetEligibilityService
import com.marketdump.strategy.AtrExitPlanner
import com.marketdump.strategy.DecisionEngineImpl
import com.marketdump.strategy.FallbackStateRegistry
import com.marketdump.strategy.PositionSizer
import com.marketdump.strategy.ReversalGuard
import com.marketdump.strategy.RiskManagerImpl
import org.koin.dsl.module

val strategyModule = module {

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        PositionSizer(config)
    }

    single { FallbackStateRegistry(get(), getOrNull<TelemetryEmitter>()) }

    single {
        AssetEligibilityService(getOrNull<TradingUniverse>() ?: StaticTradingUniverse)
    }

    single<RiskManager> {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        RiskManagerImpl(config, get(), get(), get(), get())
    }

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        ReversalGuard(config, get())
    }

    single { AtrExitPlanner(getOrNull<AppConfig>() ?: AppConfig.DEFAULT) }

    single<DecisionEngine> {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        DecisionEngineImpl(get(), get(), config, get(), get())
    }
}
