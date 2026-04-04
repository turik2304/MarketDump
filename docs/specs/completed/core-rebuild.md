# Plan: Core Module Full Rebuild — ADR-001 Alignment

## Context

The core module was built with the original ADRs. The rebuilt ADRs add: self-teaching feedback loop, hybrid knowledge retrieval, business operating model with autonomy phases, fallback governance, asset universe policy, execution quality tracking, and false non-action measurement. Full rebuild authorized — no backward compatibility constraints.

## File-by-File Changes

### 1. `model/Enums.kt` — Add business state enums

**Keep all existing enums.** Add:
- `OperatingPhase` { PAPER_SUPPORT, SUPERVISED_LIVE, FULL_AUTO }
- `FallbackTrigger` { DAILY_LOSS_EXCEEDED, WEEKLY_LOSS_EXCEEDED, INSUFFICIENT_OUTCOMES, CALIBRATION_DRIFT, AI_PROVIDERS_UNAVAILABLE, DATA_SOURCE_UNAVAILABLE, EXCHANGE_INCIDENT, LIVE_UNDERPERFORMS_PAPER }
- `FallbackMode` { NORMAL, TRADING_HALTED, FROZEN_POLICY, RISK_ONLY, ALERT_ONLY, DEGRADED_DATA }
- `DecisionStatus` { TRADE, NO_TRADE, REQUIRES_APPROVAL, BLOCKED_BY_FALLBACK }
- `AssetCategory` { ELIGIBLE, EXCLUDED_MEMECOIN, EXCLUDED_LEVERAGED, EXCLUDED_LOW_LIQUIDITY, EXCLUDED_NEW_LISTING }
- `MarketRegime` { TRENDING_UP, TRENDING_DOWN, RANGING, HIGH_VOLATILITY, LOW_VOLATILITY, UNKNOWN }

### 2. `config/AppConfig.kt` — Refactor to data class

```kotlin
data class AppConfig(
    val tradingMode: TradingMode = TradingMode.PAPER,
    val portfolioInitialUsd: Double = 10_000.0,
    val bybitMode: BybitMode = BybitMode.DEMO,
    val operatingPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
    val manualApprovalThresholdPercent: Double = 2.0,
    val maxDailyLossPercent: Double = 3.0,
    val maxWeeklyLossPercent: Double = 7.0,
    val minOutcomesForSelfTeaching: Int = 50,
    val maxCalibrationDriftPercent: Double = 30.0,
    val maxCalibrationAdjustmentPerCycle: Double = 0.15,
    val calibrationWindowDays: Int = 90,
    val degradedModeMinConfidence: Double = 0.8,
    val maxLeverage: Double = 3.0,
    val maxRankByMarketCap: Int = 30,
    val minListingAgeDays: Int = 90,
    val minVenueDepthUsd: Double = 500_000.0,
) {
    companion object { val DEFAULT = AppConfig() }
}
```

### 3. `model/MarketEvent.kt` — Minor enrichment

- `NewsSignal`: add `symbols: List<String> = emptyList()`
- All new fields have defaults → santiment remains compatible

### 4. `model/TradingDecision.kt` — Enrichment

Sealed interface adds: `triggeringSignalIds`, `autonomyPhase`, `tradingMode`
- `ProposedDecision` adds: `triggeredRules`, `confidenceBasis`
- `DecisionContext` adds: `retrievedExperiences`, `autonomyPhase`, `activeFallbacks`, `currentRegime`
- `Position` adds: `positionId`, `openedAt`
- `ExecutionResult` adds: `slippageBps`, `latencyMs`, `isMaker`, `feesUsd`

### 5. NEW: `model/Policy.kt` — Shared policy models

Move `AssetUniversePolicy` here (not in TradingDecision.kt — it's a global policy, not a decision model):

```kotlin
data class AssetUniversePolicy(...)

data class FallbackState(
    val mode: FallbackMode,
    val trigger: FallbackTrigger?,
    val activatedAt: Instant?,
    val expiresAt: Instant?,
    val description: String = "",
)
```

### 6. `model/AnalysisResult.kt` — Enrichment

- `AnalysisResult` adds: `analysisId`, `retrievedContextRefs`, `modelWeight`
- `TradingSignal` adds: `signalType: String? = null` (String, not enum — avoids coupling with santiment internal types)
- `AnalysisContext` adds: `retrievedExperiences`, `autonomyPhase`, `activeFallbacks`, `currentRegime`
- `RiskAssessment` adds: `blockingRules`, `requiresManualApproval`, `fallbackAction`

### 7. `model/DecisionOutcome.kt` — Redesign

- Add: `tradingMode`, `autonomyPhase`, `riskAdjustedScore`, `benchmarkReturnPercent`, `slippageBps`, `feesUsd`, `signalTypes`, `currentRegime`
- Replace `modelPerformance: Map<String, Boolean>` with `modelOutcomes: List<ModelOutcomeDetail>`
- Add `ModelOutcomeDetail` data class
- Add `NonActionRecord` data class (separate from outcome — different fields)

### 8. `api/EmbeddingProvider.kt` — Enrich

Add: `val modelId: String`, `val dimensions: Int`, batch `generateEmbeddings(texts)`

### 9. `api/TradeExecutor.kt` — Minor change

`closePosition(positionId: String, reason: String)` — key by position ID, not symbol

### 10. `api/RiskManager.kt` — Significant extension

Add: `haltTrading`, `resumeTrading`, `isHalted`, `activeFallbacks`, `isEligibleAsset`, `correlatedExposure`, `isInCooldown`, `currentFallbackState`

### 11. `api/DecisionEngine.kt` — Return type redesign

```kotlin
sealed interface DecisionEngineResult {
    data class Trade(val decision: TradingDecision) : DecisionEngineResult
    data class NoAction(val symbol, reason, confidence, direction) : DecisionEngineResult
    data class RequiresApproval(val decision, reason) : DecisionEngineResult
    data class BlockedByFallback(val symbol, trigger) : DecisionEngineResult
}
```

### 12. `api/Repository.kt` — Major expansion

- Extend `EmbeddingRecord` with `qualityScore`, `decayFactor`, `lastAccessedAt`
- Extend `EmbeddingRepository` with `findSimilarWeighted`, `prune`
- Extend `ModelPerformanceSnapshot` with `trustWeight`, `sampleCount`
- Add `SignalCalibrationRepository` + `SignalCalibrationEntry`
- Add `NonActionRepository`

### 13. NEW: `api/KnowledgeRetriever.kt` — Orchestration interface (NOT a repository)

Hybrid retrieval over existing repositories:
- `findDecisionsByMetricCondition(...)` — SQL
- `findSimilarAnalyses(...)` — vector
- `findSignalPatterns(...)` — SQL
- `findSimilarDecisionsInRegime(...)` — SQL filter + vector re-rank

### 14. No changes: `api/DataCollector.kt`, `api/EventBus.kt`, `config/ApiKeys.kt`, `util/Extensions.kt`

## Implementation Order

1. `model/Enums.kt` — foundation
2. `config/AppConfig.kt` — refactor
3. `model/Policy.kt` — new file
4. `model/MarketEvent.kt`, `model/TradingDecision.kt`, `model/AnalysisResult.kt`, `model/DecisionOutcome.kt`
5. `api/Repository.kt` — extend + new interfaces
6. `api/RiskManager.kt`, `api/DecisionEngine.kt`, `api/TradeExecutor.kt`, `api/EmbeddingProvider.kt`
7. `api/KnowledgeRetriever.kt` — new file
8. Santiment module fixup (if any imports break)

## Santiment Module Impact

**Minimal breaks expected** (downgraded from "zero"):
- `MarketEvent` new fields all have defaults → compatible
- `signalType` is a String, not a shared enum → no forced mapping
- `DataCollector`, `DataSource`, `SignalDirection`, `ApiKeys` → unchanged
- If `AppConfig` was referenced (it wasn't) → companion `DEFAULT` provides migration
- Santiment's internal `SignalType` enum stays internal — no forced alignment

## Verification

1. `./gradlew :core:build` — compiles
2. `./gradlew :santiment:build` — compiles
3. `./gradlew :app:build` — compiles
4. Manual review: every ADR-001 §8-11 concept has a corresponding core type
