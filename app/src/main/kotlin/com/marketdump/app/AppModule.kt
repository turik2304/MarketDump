package com.marketdump.app

import com.marketdump.app.logging.RecentEventRingBuffer
import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.EventBus
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {

    single { AppConfigLoader.load() }

    single<EventBus> { InMemoryEventBus() }

    single { WorkerHeartbeatRegistry() }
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
    single { TelemetryRetentionWorker(config = get(), repo = get<TelemetryEventRepository>(), heartbeat = get()) }

    single {
        HealthHttpServer(
            config = get<AppConfig>(),
            heartbeat = get(),
            riskManager = get<RiskManager>(),
            runtimeSnapshot = get(),
            recentEvents = get(),
        )
    }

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

    single { MarketEventPersistenceWorker(get(), get(), get(), telemetry = get(), config = get()) }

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
            aiCallAuditRepo = get(),
            heartbeat = get(),
            runtimeSnapshot = get(),
            telemetry = get(),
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
}
