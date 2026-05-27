package com.marketdump.core.config

import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
import kotlin.time.Instant

private const val DEFAULT_PORTFOLIO_INITIAL_USD = 10_000.0

/**
 * Application-level configuration shared across modules.
 *
 * Covers trading mode, operating model (ADR-001 §10), fallback thresholds (§10.2),
 * self-teaching bounds (§11.5), and asset universe defaults (§9.5).
 */
data class AppConfig(
    // --- Core ---
    val tradingMode: TradingMode = TradingMode.PAPER,
    val portfolioInitialUsd: Double = DEFAULT_PORTFOLIO_INITIAL_USD,
    val bybitMode: BybitMode = BybitMode.DEMO,

    // --- Operating model (ADR-001 §10.1) ---
    val operatingPhase: OperatingPhase = OperatingPhase.PAPER_SUPPORT,
    val manualApprovalThresholdPercent: Double = 2.0,

    // --- Risk rules (ADR-001 §9.1) ---
    val maxPositionSizePercent: Double = 5.0,
    val maxTotalExposurePercent: Double = 30.0,
    val maxRiskPerTradePercent: Double = 1.0,
    val minConsensusRatio: Double = 2.0 / 3.0,
    val minAverageConfidence: Double = 0.6,
    val cooldownMinutes: Long = 60,

    // --- Risk / fallback thresholds (ADR-001 §9, §10.2) ---
    val maxDailyLossPercent: Double = 3.0,
    val maxWeeklyLossPercent: Double = 7.0,
    val maxLeverage: Double = 3.0,
    val degradedModeMinConfidence: Double = 0.8,

    // --- Self-teaching bounds (ADR-001 §11.5) ---
    val minOutcomesForSelfTeaching: Int = 50,
    val maxCalibrationDriftPercent: Double = 30.0,
    val maxCalibrationAdjustmentPerCycle: Double = 0.15,
    val calibrationWindowDays: Int = 90,
    val selfCalibrationEnabled: Boolean = true,

    // --- Analysis cycle (ADR-001 §7.4) ---
    val analysisCycleIntervalMinutes: Long = 240,
    val analysisEnabled: Boolean = true,

    // --- Reversal-triggered close (ADR-005) ---
    val reversalConfidenceThreshold: Double = 0.75,
    val reversalConfirmationCycles: Int = 1,
    val reversalEnabled: Boolean = true,
    val reversalShadowMode: Boolean = true,

    // --- Outcome reconciliation (Phase 2a) ---
    val outcomeReconciliationEnabled: Boolean = true,
    val outcomeReconciliationIntervalMinutes: Long = 2,
    val outcomeLookbackMinutesSlack: Long = 1,
    val outcomeOrphanHours: Double = 6.0,
    val reconcileDecisionsAfter: Instant? = null,

    // --- AI provider rollout (Phase 2b) ---
    val aiDailySpendCapUsd: Double = 10.0,
    val calibrationDecisionsAfter: Instant? = null,
    val aiAnthropicThinkingBudgetTokens: Int = 16_000,
    val aiOpenAiReasoningEffort: String = "high",
    val aiGeminiThinkingBudgetTokens: Int = 16_000,
    val aiCallTimeoutSeconds: Long = 120,

    // --- Asset universe (ADR-001 §9.5) ---
    val primarySymbols: List<String> = listOf("BTCUSDT", "ETHUSDT"),
    val secondarySymbols: List<String> = listOf("SOLUSDT", "BNBUSDT", "XRPUSDT", "ADAUSDT", "AVAXUSDT", "LINKUSDT"),
    val maxRankByMarketCap: Int = 30,
    val minListingAgeDays: Int = 90,
    val minVenueDepthUsd: Double = 500_000.0,

    // --- Ops / runtime hardening (Phase 3b-ops) ---
    val healthPort: Int = 8081,
    val healthBindHost: String = "127.0.0.1",

    // --- Telemetry (Phase 3c-telemetry) ---
    val structuredLoggingEnabled: Boolean = true,
    val telemetryDbEnabled: Boolean = true,
    val telemetryRetentionInfoDays: Int = 30,
    val telemetryRetentionWarnErrorDays: Int = 90,
    val telemetryAggregationFlushEvery: Int = 100,

    // --- Santiment quota & soft-degrade ---
    // Defaults match Sanbase Max ($249/mo). Bump santimentMonthlyQuotaLimit to
    // 1_200_000 (and thresholds proportionally) when upgrading to Business Max.
    val santimentSoftDegradeEnabled: Boolean = true,
    val santimentMonthlyQuotaLimit: Int = 80_000,
    val santimentSoftDegradeThreshold: Int = 70_000,
    val santimentQuotaPressureThreshold: Int = 10_000,
) {
    companion object {
        val DEFAULT = AppConfig()
    }
}
