package com.marketdump.strategy.di

import com.marketdump.core.api.DecisionEngine
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.strategy.AntiWhipsawRestraint
import com.marketdump.strategy.AssetEligibilityService
import com.marketdump.strategy.AtrExitPlanner
import com.marketdump.strategy.DecisionEngineImpl
import com.marketdump.strategy.FallbackStateRegistry
import com.marketdump.strategy.PositionSizer
import com.marketdump.strategy.ReversalGuard
import com.marketdump.strategy.RiskManagerImpl
import com.marketdump.strategy.direction.CommitteeDirectionSource
import com.marketdump.strategy.direction.TrendDirectionSource
import org.koin.core.qualifier.named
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

    // Loop 25 anti-whipsaw restraint: DecisionOutcomeRepository + DecisionRepository (storage) +
    // FallbackStateRegistry (above). Flag-gated OFF by default → no-op until MARKETDUMP_ANTI_WHIPSAW_ENABLED.
    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        AntiWhipsawRestraint(config, get(), get(), get(), getOrNull<TelemetryEmitter>())
    }

    single<RiskManager> {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        RiskManagerImpl(config, get(), get(), get(), get(), get())
    }

    single {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        ReversalGuard(config, get())
    }

    single { AtrExitPlanner(getOrNull<AppConfig>() ?: AppConfig.DEFAULT) }

    // v2 seam: the TRADING direction source, selected by config. COMMITTEE (default) is the
    // extracted v1 consensus — byte-identical behavior. TREND is the mechanical 4h-slope rule
    // (PAPER+DEMO-only, enforced at boot by AppConfigLoader.validateDirectionSourceConfig).
    single<DirectionSource> {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        when (config.directionSource) {
            DirectionSourceKind.COMMITTEE -> CommitteeDirectionSource(config, get())
            DirectionSourceKind.TREND -> TrendDirectionSource(config, get(named("bybit")))
        }
    }

    // The DARK-evaluation trend source: constructed unconditionally (regardless of the trading
    // source) so the cycle worker can journal what the trend rule WOULD have decided every
    // cycle — the provider-free population Gate B needs. Zero effect on the trade path.
    single<DirectionSource>(named("trendEvaluation")) {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        TrendDirectionSource(config, get(named("bybit")))
    }

    single<DecisionEngine> {
        val config: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        DecisionEngineImpl(
            get<RiskManager>(),
            get<ReversalGuard>(),
            config,
            get<ModelPerformanceRepository>(),
            get<AtrExitPlanner>(),
            get<DirectionSource>(),
        )
    }
}
