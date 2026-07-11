package com.marketdump.storage.di

import com.marketdump.core.api.AiCallAuditRepository
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.DirectionEvaluationRepository
import com.marketdump.core.api.EmbeddingRepository
import com.marketdump.core.api.FallbackStateRepository
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.api.TelemetryEventRepository
import com.marketdump.storage.DatabaseFactory
import com.marketdump.storage.repository.ExposedAiCallAuditRepository
import com.marketdump.storage.repository.ExposedAnalysisResultRepository
import com.marketdump.storage.repository.ExposedDecisionOutcomeRepository
import com.marketdump.storage.repository.ExposedDecisionRepository
import com.marketdump.storage.repository.ExposedDirectionEvaluationRepository
import com.marketdump.storage.repository.ExposedEmbeddingRepository
import com.marketdump.storage.repository.ExposedFallbackStateRepository
import com.marketdump.storage.repository.ExposedMarketEventRepository
import com.marketdump.storage.repository.ExposedModelPerformanceRepository
import com.marketdump.storage.repository.ExposedNonActionRepository
import com.marketdump.storage.repository.ExposedSignalCalibrationRepository
import com.marketdump.storage.repository.ExposedTelemetryEventRepository
import org.koin.dsl.module

val storageModule = module {

    single(createdAtStart = true) { DatabaseFactory().apply { init() } }

    single<MarketEventRepository> { ExposedMarketEventRepository() }
    single<AnalysisResultRepository> { ExposedAnalysisResultRepository() }
    single<DecisionRepository> { ExposedDecisionRepository() }
    single<DecisionOutcomeRepository> { ExposedDecisionOutcomeRepository() }
    single<EmbeddingRepository> { ExposedEmbeddingRepository() }
    single<ModelPerformanceRepository> { ExposedModelPerformanceRepository() }
    single<SignalCalibrationRepository> { ExposedSignalCalibrationRepository() }
    single<NonActionRepository> { ExposedNonActionRepository() }
    single<DirectionEvaluationRepository> { ExposedDirectionEvaluationRepository() }
    single<AiCallAuditRepository> { ExposedAiCallAuditRepository() }
    single<FallbackStateRepository> { ExposedFallbackStateRepository() }
    single<TelemetryEventRepository> { ExposedTelemetryEventRepository() }
}
