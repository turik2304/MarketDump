package com.marketdump.app

import com.marketdump.app.logging.RecentEventRingBuffer
import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.DirectionEvaluationRepository
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.EventBus
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.health.WorkerHeartbeat
import com.marketdump.core.logging.TelemetryEmitter
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {

    single { AppConfigLoader.load() }

    // Centralized asset universe (replaces AppConfig.primarySymbols/secondarySymbols).
    // StaticTradingUniverse hardcodes BTC + ETH for the Phase 3 paper run; a future
    // engine-driven implementation can replace this binding without touching consumers.
    single<TradingUniverse> { StaticTradingUniverse }

    single<EventBus> { InMemoryEventBus() }

    single { WorkerHeartbeatRegistry() }
    single<WorkerHeartbeat> { get<WorkerHeartbeatRegistry>() } // Loop 20: cross-module heartbeat port (bybit PositionReconciler)
    single { WorkerHealthPolicy(get()) }
    single { RuntimeSnapshot() }

    // --- Telemetry (Phase 3c-telemetry) ---
    // App-owned scope so shutdown drains inflight DB writes (codex review fix #5).
    single(named("telemetryScope")) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("telemetry"))
    }
    single { RecentEventRingBuffer() }
    single {
        TelemetryEventLogger(
            repo = get<TelemetryEventRepository>(),
            telemetryScope = get(named("telemetryScope")),
            recentBuffer = get(),
            module = "app",
        )
    }
    // Default core-port binding (module="app") for app-layer workers that inject
    // TelemetryEmitter by interface.
    single<TelemetryEmitter> { get<TelemetryEventLogger>() }

    // Santiment-stamped emitter — same scope/buffer/repo, different module tag so
    // `telemetry_events.module` correctly says "santiment" for SANTIMENT_* rows.
    single<TelemetryEmitter>(named("santimentTelemetry")) {
        TelemetryEventLogger(
            repo = get<TelemetryEventRepository>(),
            telemetryScope = get(named("telemetryScope")),
            recentBuffer = get(),
            module = "santiment",
        )
    }
    single { TelemetryRetentionWorker(config = get(), repo = get<TelemetryEventRepository>(), heartbeat = get()) }

    single {
        HealthHttpServer(
            config = get<AppConfig>(),
            heartbeat = get(),
            workerHealthPolicy = get(),
            riskManager = get<RiskManager>(),
            runtimeSnapshot = get(),
            recentEvents = get(),
            santimentQuotaState = getOrNull<SantimentQuotaState>(),
            tradingUniverse = getOrNull<TradingUniverse>(),
        )
    }

    single {
        WorkerLivenessWatchdog(
            config = get<AppConfig>(),
            heartbeat = get(),
            policy = get(),
            telemetry = get(),
        )
    }

    single {
        val config = get<AppConfig>()
        // santimentEnabled=false = the CLEAN polling gate: the collector is never registered, so no
        // poller coroutines start and no Santiment request is ever made. Bybit remains mandatory.
        // The shared HttpClient stays in the close list either way (idle when unused — closing an
        // unstarted client is harmless; excluding it would leak on shutdown for any other consumer).
        val collectors = buildList {
            if (config.santimentEnabled) add(get<DataCollector>(named("santiment")))
            add(get<DataCollector>(named("bybit")))
        }
        // Santiment's (unqualified) HttpClient is only RESOLVED — i.e. constructed — when the
        // integration is enabled; the clean gate registers neither the collector nor its client
        // (an eagerly-built idle client would contradict "never registered when disabled").
        val httpClients = buildList {
            if (config.santimentEnabled) add(get<HttpClient>())
            add(get<HttpClient>(named("bybitRestHttp")))
            add(get<HttpClient>(named("bybitWsHttp")))
        }
        PipelineCoordinator(collectors, get(), httpClients)
    }

    single { MarketEventPersistenceWorker(get(), get(), get(), telemetry = get(), config = get()) }

    single {
        AnalysisContextBuilder(
            marketEventRepo = get(),
            klineProvider = get<KlineProvider>(named("bybit")),
            config = get(),
        )
    }

    single {
        AnalysisCycleWorker(
            config = get(),
            tradingUniverse = get(),
            providers = getAll<AiAnalysisProvider>(),
            decisionEngine = get(),
            tradeExecutor = get<TradeExecutor>(named("bybit")),
            riskManager = get(),
            analysisContextBuilder = get(),
            analysisResultRepo = get(),
            decisionRepo = get(),
            nonActionRepo = get(),
            aiCallAuditRepo = get(),
            heartbeat = get(),
            runtimeSnapshot = get(),
            telemetry = get(),
            // v2: trading direction source (config-selected in strategyModule), the dark
            // trend-evaluation lane, and the journal both lanes write to.
            directionSource = get<DirectionSource>(),
            trendEvaluationSource = get<DirectionSource>(named("trendEvaluation")),
            directionEvaluationRepo = get<DirectionEvaluationRepository>(),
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
            heartbeat = get(),
            telemetry = get(),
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
            heartbeat = get(),
            telemetry = get(),
        )
    }

    single {
        NonActionScoringWorker(
            config = get(),
            nonActionRepo = get(),
            klineProvider = get<KlineProvider>(named("bybit")),
            heartbeat = get(),
            telemetry = get(),
        )
    }
}
