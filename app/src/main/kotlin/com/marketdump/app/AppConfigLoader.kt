package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
import com.marketdump.core.model.TrendVariant
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Builds an [AppConfig] by layering env-var and system-property overrides on top
 * of [AppConfig.DEFAULT] (Phase 3b-ops).
 *
 * Precedence (highest first):
 *   1. `env[MARKETDUMP_<KEY>]`
 *   2. `System.getProperty("marketdump.<key>")`
 *   3. [AppConfig.DEFAULT] field default
 *
 * Only typical operator knobs are overridable — full config surface would be
 * fragile to expose without a schema. Parse errors per-field are logged and
 * fall through to the default so a bad env var never crashes the process.
 */
object AppConfigLoader {

    fun load(
        env: Map<String, String> = System.getenv(),
        sysProps: Map<String, String> = System.getProperties()
            .entries
            .mapNotNull { (k, v) ->
                val ks = k as? String ?: return@mapNotNull null
                val vs = v as? String ?: return@mapNotNull null
                ks to vs
            }
            .toMap(),
        base: AppConfig = AppConfig.DEFAULT,
    ): AppConfig {
        fun raw(envKey: String, sysPropKey: String): String? =
            env[envKey] ?: sysProps[sysPropKey]

        fun parsed(envKey: String, sysPropKey: String): String? {
            val v = raw(envKey, sysPropKey)
            return if (v.isNullOrBlank()) null else v
        }

        fun parseDouble(field: String, s: String, fallback: Double): Double =
            runCatching { s.trim().toDouble() }
                .onFailure { logger.warn { "$field: malformed value '$s' — falling back to default $fallback" } }
                .getOrDefault(fallback)

        fun parseInt(field: String, s: String, fallback: Int): Int =
            runCatching { s.trim().toInt() }
                .onFailure { logger.warn { "$field: malformed value '$s' — falling back to default $fallback" } }
                .getOrDefault(fallback)

        fun parseBoolean(field: String, s: String, fallback: Boolean): Boolean =
            runCatching {
                when (s.trim().lowercase()) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> error("not a boolean: $s")
                }
            }.onFailure { logger.warn { "$field: malformed boolean '$s' — falling back to default $fallback" } }
                .getOrDefault(fallback)

        fun parseInstant(field: String, s: String, fallback: Instant?): Instant? =
            runCatching { Instant.parse(s.trim()) }
                .onFailure { logger.warn { "$field: malformed ISO-8601 instant '$s' — falling back to default $fallback" } }
                .getOrDefault(fallback)

        fun <T : Enum<T>> parseEnum(
            field: String,
            s: String,
            values: Array<T>,
            fallback: T,
        ): T = values.firstOrNull { it.name.equals(s.trim(), ignoreCase = true) }
            .also {
                if (it == null) logger.warn {
                    "$field: unknown enum '$s' — falling back to default $fallback (valid: ${values.joinToString { v -> v.name }})"
                }
            }
            ?: fallback

        fun parseLong(field: String, s: String, fallback: Long): Long =
            runCatching { s.trim().toLong() }
                .onFailure { logger.warn { "$field: malformed value '$s' — falling back to default $fallback" } }
                .getOrDefault(fallback)

        // Validate against a fixed choice set; warn + fall back to default — never throws, so a
        // typo in a Coolify env var can't block startup. Returns the canonical-cased value.
        fun parseChoice(field: String, s: String, allowed: Set<String>, fallback: String): String =
            allowed.firstOrNull { it.equals(s.trim(), ignoreCase = true) }
                ?: fallback.also {
                    logger.warn { "$field: unknown value '$s' — falling back to default '$fallback' (valid: ${allowed.joinToString()})" }
                }

        // Parse an int and clamp to a max (warn on clamp) — guards vendor model output caps.
        fun parseIntCapped(field: String, s: String, fallback: Int, max: Int): Int {
            val v = parseInt(field, s, fallback)
            if (v > max) logger.warn { "$field: $v exceeds max $max — clamping to $max" }
            return v.coerceAtMost(max)
        }

        // FAIL-CLOSED (Loop 38 flat-park): the spend cap is the committee-off switch — a malformed
        // value must never warn-and-fall-back to the default and silently resume spending, and
        // "NaN" PARSES as a Double that defeats the `spent >= cap` gate (always false). Strict
        // parse for THIS key only; every other knob keeps the generic warn-and-fallback semantics.
        val aiDailySpend = parsed("MARKETDUMP_AI_DAILY_SPEND_CAP_USD", "marketdump.aiDailySpendCapUsd")
            ?.let {
                val v = it.trim().toDoubleOrNull()
                require(v != null && v.isFinite() && v >= 0.0) {
                    "Invalid config: MARKETDUMP_AI_DAILY_SPEND_CAP_USD='$it' must be a finite number >= 0 " +
                        "(0 = deliberate committee-off flat-park) — refusing the ${base.aiDailySpendCapUsd} fallback"
                }
                v
            }
            ?: base.aiDailySpendCapUsd

        val aiAnthropicEffort = parsed("MARKETDUMP_AI_ANTHROPIC_THINKING_EFFORT", "marketdump.aiAnthropicThinkingEffort")
            ?.let { parseChoice("aiAnthropicThinkingEffort", it, setOf("low", "medium", "high", "xhigh", "max"), base.aiAnthropicThinkingEffort) }
            ?: base.aiAnthropicThinkingEffort

        val aiAnthropicMaxTokens = parsed("MARKETDUMP_AI_ANTHROPIC_MAX_TOKENS", "marketdump.aiAnthropicMaxTokens")
            ?.let { parseIntCapped("aiAnthropicMaxTokens", it, base.aiAnthropicMaxTokens, 128_000) }
            ?: base.aiAnthropicMaxTokens

        val aiOpenAiEffort = parsed("MARKETDUMP_AI_OPENAI_REASONING_EFFORT", "marketdump.aiOpenAiReasoningEffort")
            ?.let { parseChoice("aiOpenAiReasoningEffort", it, setOf("none", "low", "medium", "high", "xhigh"), base.aiOpenAiReasoningEffort) }
            ?: base.aiOpenAiReasoningEffort

        val aiOpenAiMaxOutputTokens = parsed("MARKETDUMP_AI_OPENAI_MAX_OUTPUT_TOKENS", "marketdump.aiOpenAiMaxOutputTokens")
            ?.let { parseIntCapped("aiOpenAiMaxOutputTokens", it, base.aiOpenAiMaxOutputTokens, 128_000) }
            ?: base.aiOpenAiMaxOutputTokens

        val aiGeminiThinkingLevel = parsed("MARKETDUMP_AI_GEMINI_THINKING_LEVEL", "marketdump.aiGeminiThinkingLevel")
            ?.let { parseChoice("aiGeminiThinkingLevel", it, setOf("minimal", "low", "medium", "high"), base.aiGeminiThinkingLevel) }
            ?: base.aiGeminiThinkingLevel

        val aiGeminiMaxOutputTokens = parsed("MARKETDUMP_AI_GEMINI_MAX_OUTPUT_TOKENS", "marketdump.aiGeminiMaxOutputTokens")
            ?.let { parseIntCapped("aiGeminiMaxOutputTokens", it, base.aiGeminiMaxOutputTokens, 65_536) }
            ?: base.aiGeminiMaxOutputTokens

        val aiCallTimeout = parsed("MARKETDUMP_AI_CALL_TIMEOUT_SECONDS", "marketdump.aiCallTimeoutSeconds")
            ?.let { parseLong("aiCallTimeoutSeconds", it, base.aiCallTimeoutSeconds) }
            ?: base.aiCallTimeoutSeconds

        val calibrationCutoff = parsed("MARKETDUMP_CALIBRATION_DECISIONS_AFTER", "marketdump.calibrationDecisionsAfter")
            ?.let { parseInstant("calibrationDecisionsAfter", it, base.calibrationDecisionsAfter) }
            ?: base.calibrationDecisionsAfter

        val operatingPhase = parsed("MARKETDUMP_OPERATING_PHASE", "marketdump.operatingPhase")
            ?.let { parseEnum("operatingPhase", it, OperatingPhase.entries.toTypedArray(), base.operatingPhase) }
            ?: base.operatingPhase

        val tradingMode = parsed("MARKETDUMP_TRADING_MODE", "marketdump.tradingMode")
            ?.let { parseEnum("tradingMode", it, TradingMode.entries.toTypedArray(), base.tradingMode) }
            ?: base.tradingMode

        val bybitMode = parsed("MARKETDUMP_BYBIT_MODE", "marketdump.bybitMode")
            ?.let { parseEnum("bybitMode", it, BybitMode.entries.toTypedArray(), base.bybitMode) }
            ?: base.bybitMode

        val healthPort = parsed("MARKETDUMP_HEALTH_PORT", "marketdump.healthPort")
            ?.let { parseInt("healthPort", it, base.healthPort) }
            ?: base.healthPort

        val healthBindHost = parsed("MARKETDUMP_HEALTH_BIND_HOST", "marketdump.healthBindHost")
            ?: base.healthBindHost

        val analysisEnabled = parsed("MARKETDUMP_ANALYSIS_ENABLED", "marketdump.analysisEnabled")
            ?.let { parseBoolean("analysisEnabled", it, base.analysisEnabled) }
            ?: base.analysisEnabled

        val selfCalibrationEnabled = parsed("MARKETDUMP_SELF_CALIBRATION_ENABLED", "marketdump.selfCalibrationEnabled")
            ?.let { parseBoolean("selfCalibrationEnabled", it, base.selfCalibrationEnabled) }
            ?: base.selfCalibrationEnabled

        // --- Strategy / risk tuning knobs ---
        // Env-exposed so experiments (gate/cadence/risk) are a Coolify env change + redeploy rather than
        // a code change each loop (docs/ops/loop A.P0). Defaults are unchanged — absent env = current behavior.
        // [PAPER-ONLY] permissive values (lower gate, faster cadence) must never enter a LIVE profile.
        val minAverageConfidence = parsed("MARKETDUMP_MIN_AVERAGE_CONFIDENCE", "marketdump.minAverageConfidence")
            ?.let { parseDouble("minAverageConfidence", it, base.minAverageConfidence) }
            ?: base.minAverageConfidence

        val minConsensusRatio = parsed("MARKETDUMP_MIN_CONSENSUS_RATIO", "marketdump.minConsensusRatio")
            ?.let { parseDouble("minConsensusRatio", it, base.minConsensusRatio) }
            ?: base.minConsensusRatio

        val analysisCycleIntervalMinutes = parsed("MARKETDUMP_ANALYSIS_CYCLE_INTERVAL_MINUTES", "marketdump.analysisCycleIntervalMinutes")
            ?.let { parseLong("analysisCycleIntervalMinutes", it, base.analysisCycleIntervalMinutes) }
            ?: base.analysisCycleIntervalMinutes

        val minOutcomesForSelfTeaching = parsed("MARKETDUMP_MIN_OUTCOMES_FOR_SELF_TEACHING", "marketdump.minOutcomesForSelfTeaching")
            ?.let { parseInt("minOutcomesForSelfTeaching", it, base.minOutcomesForSelfTeaching) }
            ?: base.minOutcomesForSelfTeaching

        val maxDailyLossPercent = parsed("MARKETDUMP_MAX_DAILY_LOSS_PERCENT", "marketdump.maxDailyLossPercent")
            ?.let { parseDouble("maxDailyLossPercent", it, base.maxDailyLossPercent) }
            ?: base.maxDailyLossPercent

        val maxWeeklyLossPercent = parsed("MARKETDUMP_MAX_WEEKLY_LOSS_PERCENT", "marketdump.maxWeeklyLossPercent")
            ?.let { parseDouble("maxWeeklyLossPercent", it, base.maxWeeklyLossPercent) }
            ?: base.maxWeeklyLossPercent

        val cooldownMinutes = parsed("MARKETDUMP_COOLDOWN_MINUTES", "marketdump.cooldownMinutes")
            ?.let { parseLong("cooldownMinutes", it, base.cooldownMinutes) }
            ?: base.cooldownMinutes

        // Outcome reconciliation tuning (C.P0′). Out-of-range values fall back to the default rather than
        // crash boot; AppConfig's init require() is the belt-and-suspenders for programmatic construction.
        val outcomeOrphanHours = parsed("MARKETDUMP_OUTCOME_ORPHAN_HOURS", "marketdump.outcomeOrphanHours")
            ?.let { parseDouble("outcomeOrphanHours", it, base.outcomeOrphanHours) }
            ?.takeIf { it > 0.0 }
            ?: base.outcomeOrphanHours

        // 0 is VALID here: it restores the legacy first-flat-tick orphan close (env kill-switch).
        val outcomeOrphanFlatGraceMinutes = parsed("MARKETDUMP_OUTCOME_ORPHAN_FLAT_GRACE_MINUTES", "marketdump.outcomeOrphanFlatGraceMinutes")
            ?.let { parseLong("outcomeOrphanFlatGraceMinutes", it, base.outcomeOrphanFlatGraceMinutes) }
            ?.takeIf { it >= 0 }
            ?: base.outcomeOrphanFlatGraceMinutes

        // C.P1: outcomePositionMatchGraceMinutes is retired — Bybit one-way position.createdTime is sticky, so the
        // openedAt-grace attribution match was dead code. Warn once if the retired knob is still set, then ignore.
        if (parsed("MARKETDUMP_OUTCOME_POSITION_MATCH_GRACE_MINUTES", "marketdump.outcomePositionMatchGraceMinutes") != null) {
            logger.warn { "MARKETDUMP_OUTCOME_POSITION_MATCH_GRACE_MINUTES retired and ignored (C.P1)" }
        }

        val maxRiskPerTradePercent = parsed("MARKETDUMP_MAX_RISK_PER_TRADE_PERCENT", "marketdump.maxRiskPerTradePercent")
            ?.let { parseDouble("maxRiskPerTradePercent", it, base.maxRiskPerTradePercent) }
            ?: base.maxRiskPerTradePercent

        val maxPositionSizePercent = parsed("MARKETDUMP_MAX_POSITION_SIZE_PERCENT", "marketdump.maxPositionSizePercent")
            ?.let { parseDouble("maxPositionSizePercent", it, base.maxPositionSizePercent) }
            ?: base.maxPositionSizePercent

        val reversalConfidenceThreshold = parsed("MARKETDUMP_REVERSAL_CONFIDENCE_THRESHOLD", "marketdump.reversalConfidenceThreshold")
            ?.let { parseDouble("reversalConfidenceThreshold", it, base.reversalConfidenceThreshold) }
            ?: base.reversalConfidenceThreshold

        // --- Anti-whipsaw restraint (Loop 25, flag-gated; OFF by default → no behavior change).
        // Out-of-range cycle/threshold values fall back to default rather than crash boot; AppConfig's
        // init require() is the belt-and-suspenders. The enabled⇒PAPER+DEMO invariant is enforced by
        // validateAntiWhipsawConfig (boot-fail) below. ---
        val antiWhipsawEnabled = parsed("MARKETDUMP_ANTI_WHIPSAW_ENABLED", "marketdump.antiWhipsawEnabled")
            ?.let { parseBoolean("antiWhipsawEnabled", it, base.antiWhipsawEnabled) }
            ?: base.antiWhipsawEnabled

        val antiWhipsawStopCountThreshold = parsed("MARKETDUMP_ANTI_WHIPSAW_STOP_COUNT_THRESHOLD", "marketdump.antiWhipsawStopCountThreshold")
            ?.let { parseInt("antiWhipsawStopCountThreshold", it, base.antiWhipsawStopCountThreshold) }
            ?.takeIf { it > 0 }
            ?: base.antiWhipsawStopCountThreshold

        val antiWhipsawLookbackCycles = parsed("MARKETDUMP_ANTI_WHIPSAW_LOOKBACK_CYCLES", "marketdump.antiWhipsawLookbackCycles")
            ?.let { parseInt("antiWhipsawLookbackCycles", it, base.antiWhipsawLookbackCycles) }
            ?.takeIf { it > 0 }
            ?: base.antiWhipsawLookbackCycles

        val antiWhipsawCooldownCycles = parsed("MARKETDUMP_ANTI_WHIPSAW_COOLDOWN_CYCLES", "marketdump.antiWhipsawCooldownCycles")
            ?.let { parseInt("antiWhipsawCooldownCycles", it, base.antiWhipsawCooldownCycles) }
            ?.takeIf { it > 0 }
            ?: base.antiWhipsawCooldownCycles

        // --- v2 direction source + execution mode (defaults preserve v1 behavior; non-default
        // modes are PAPER+DEMO-only, enforced by the boot-fail validators below). ---
        val directionSource = parsed("MARKETDUMP_DIRECTION_SOURCE", "marketdump.directionSource")
            ?.let { parseEnum("directionSource", it, DirectionSourceKind.entries.toTypedArray(), base.directionSource) }
            ?: base.directionSource

        val trendVariant = parsed("MARKETDUMP_TREND_VARIANT", "marketdump.trendVariant")
            ?.let { parseEnum("trendVariant", it, TrendVariant.entries.toTypedArray(), base.trendVariant) }
            ?: base.trendVariant

        val trendMinAbsSlopePct = parsed("MARKETDUMP_TREND_MIN_ABS_SLOPE_PERCENT", "marketdump.trendMinAbsSlopePct")
            ?.let { parseDouble("trendMinAbsSlopePct", it, base.trendMinAbsSlopePct) }
            ?.takeIf { it >= 0.0 }
            ?: base.trendMinAbsSlopePct

        val darkTrendEvaluationEnabled = parsed("MARKETDUMP_DARK_TREND_EVALUATION_ENABLED", "marketdump.darkTrendEvaluationEnabled")
            ?.let { parseBoolean("darkTrendEvaluationEnabled", it, base.darkTrendEvaluationEnabled) }
            ?: base.darkTrendEvaluationEnabled

        val executionMode = parsed("MARKETDUMP_EXECUTION_MODE", "marketdump.executionMode")
            ?.let { parseEnum("executionMode", it, ExecutionMode.entries.toTypedArray(), base.executionMode) }
            ?: base.executionMode

        // --- Adaptive (ATR) exits (C.P0, flag-gated; OFF by default) ---
        val exitAtrEnabled = parsed("MARKETDUMP_EXIT_ATR_ENABLED", "marketdump.exitAtrEnabled")
            ?.let { parseBoolean("exitAtrEnabled", it, base.exitAtrEnabled) }
            ?: base.exitAtrEnabled

        val exitAtrInterval = parsed("MARKETDUMP_EXIT_ATR_INTERVAL", "marketdump.exitAtrInterval")
            ?: base.exitAtrInterval

        val exitAtrPeriod = parsed("MARKETDUMP_EXIT_ATR_PERIOD", "marketdump.exitAtrPeriod")
            ?.let { parseInt("exitAtrPeriod", it, base.exitAtrPeriod) }
            ?: base.exitAtrPeriod

        val exitAtrStopMultiplier = parsed("MARKETDUMP_EXIT_ATR_STOP_MULTIPLIER", "marketdump.exitAtrStopMultiplier")
            ?.let { parseDouble("exitAtrStopMultiplier", it, base.exitAtrStopMultiplier) }
            ?: base.exitAtrStopMultiplier

        val exitRewardRiskRatio = parsed("MARKETDUMP_EXIT_REWARD_RISK_RATIO", "marketdump.exitRewardRiskRatio")
            ?.let { parseDouble("exitRewardRiskRatio", it, base.exitRewardRiskRatio) }
            ?: base.exitRewardRiskRatio

        val exitMinStopPercent = parsed("MARKETDUMP_EXIT_MIN_STOP_PERCENT", "marketdump.exitMinStopPercent")
            ?.let { parseDouble("exitMinStopPercent", it, base.exitMinStopPercent) }
            ?: base.exitMinStopPercent

        val exitMaxStopPercent = parsed("MARKETDUMP_EXIT_MAX_STOP_PERCENT", "marketdump.exitMaxStopPercent")
            ?.let { parseDouble("exitMaxStopPercent", it, base.exitMaxStopPercent) }
            ?: base.exitMaxStopPercent

        val exitAtrFallbackToFixed = parsed("MARKETDUMP_EXIT_ATR_FALLBACK_TO_FIXED", "marketdump.exitAtrFallbackToFixed")
            ?.let { parseBoolean("exitAtrFallbackToFixed", it, base.exitAtrFallbackToFixed) }
            ?: base.exitAtrFallbackToFixed

        val exitBacktestLookbackDays = parsed("MARKETDUMP_EXIT_BACKTEST_LOOKBACK_DAYS", "marketdump.exitBacktestLookbackDays")
            ?.let { parseInt("exitBacktestLookbackDays", it, base.exitBacktestLookbackDays) }
            ?: base.exitBacktestLookbackDays

        val exitBacktestPathInterval = parsed("MARKETDUMP_EXIT_BACKTEST_PATH_INTERVAL", "marketdump.exitBacktestPathInterval")
            ?: base.exitBacktestPathInterval

        val exitBacktestFeeBps = parsed("MARKETDUMP_EXIT_BACKTEST_FEE_BPS", "marketdump.exitBacktestFeeBps")
            ?.let { parseDouble("exitBacktestFeeBps", it, base.exitBacktestFeeBps) }
            ?: base.exitBacktestFeeBps

        val exitBacktestSlippageBps = parsed("MARKETDUMP_EXIT_BACKTEST_SLIPPAGE_BPS", "marketdump.exitBacktestSlippageBps")
            ?.let { parseDouble("exitBacktestSlippageBps", it, base.exitBacktestSlippageBps) }
            ?: base.exitBacktestSlippageBps

        // v2 ExitKind fee split. Null (unset) = FOLLOW exitBacktestFeeBps, resolved at use time
        // in the cost model — so a lone MARKETDUMP_EXIT_BACKTEST_FEE_BPS override still moves all
        // three legs; individually-set fields win for maker-vs-taker sweeps.
        val exitBacktestEntryFeeBps = parsed("MARKETDUMP_EXIT_BACKTEST_ENTRY_FEE_BPS", "marketdump.exitBacktestEntryFeeBps")
            ?.let { parseDouble("exitBacktestEntryFeeBps", it, exitBacktestFeeBps) }
            ?.takeIf { it >= 0.0 }
            ?: base.exitBacktestEntryFeeBps

        val exitBacktestTpFeeBps = parsed("MARKETDUMP_EXIT_BACKTEST_TP_FEE_BPS", "marketdump.exitBacktestTpFeeBps")
            ?.let { parseDouble("exitBacktestTpFeeBps", it, exitBacktestFeeBps) }
            ?.takeIf { it >= 0.0 }
            ?: base.exitBacktestTpFeeBps

        val exitBacktestSlFeeBps = parsed("MARKETDUMP_EXIT_BACKTEST_SL_FEE_BPS", "marketdump.exitBacktestSlFeeBps")
            ?.let { parseDouble("exitBacktestSlFeeBps", it, exitBacktestFeeBps) }
            ?.takeIf { it >= 0.0 }
            ?: base.exitBacktestSlFeeBps

        // --- NonAction counterfactual scoring (B.P0′, eval-only). Out-of-range values fall back to the
        // default rather than crash boot; AppConfig's init require() is the belt-and-suspenders. ---
        val nonActionScoringEnabled = parsed("MARKETDUMP_NONACTION_SCORING_ENABLED", "marketdump.nonActionScoringEnabled")
            ?.let { parseBoolean("nonActionScoringEnabled", it, base.nonActionScoringEnabled) }
            ?: base.nonActionScoringEnabled

        val nonActionScoringIntervalMinutes = parsed("MARKETDUMP_NONACTION_SCORING_INTERVAL_MINUTES", "marketdump.nonActionScoringIntervalMinutes")
            ?.let { parseLong("nonActionScoringIntervalMinutes", it, base.nonActionScoringIntervalMinutes) }
            ?.takeIf { it > 0 }
            ?: base.nonActionScoringIntervalMinutes

        val nonActionScoringHorizonHours = parsed("MARKETDUMP_NONACTION_SCORING_HORIZON_HOURS", "marketdump.nonActionScoringHorizonHours")
            ?.let { parseDouble("nonActionScoringHorizonHours", it, base.nonActionScoringHorizonHours) }
            ?.takeIf { it > 0.0 }
            ?: base.nonActionScoringHorizonHours

        val nonActionScoringPathInterval = parsed("MARKETDUMP_NONACTION_SCORING_PATH_INTERVAL", "marketdump.nonActionScoringPathInterval")
            ?: base.nonActionScoringPathInterval

        val nonActionScoringMaxAgeHours = parsed("MARKETDUMP_NONACTION_SCORING_MAX_AGE_HOURS", "marketdump.nonActionScoringMaxAgeHours")
            ?.let { parseDouble("nonActionScoringMaxAgeHours", it, base.nonActionScoringMaxAgeHours) }
            ?.takeIf { it > 0.0 }
            ?: base.nonActionScoringMaxAgeHours

        val nonActionScoringBatchSize = parsed("MARKETDUMP_NONACTION_SCORING_BATCH_SIZE", "marketdump.nonActionScoringBatchSize")
            ?.let { parseInt("nonActionScoringBatchSize", it, base.nonActionScoringBatchSize) }
            ?.takeIf { it > 0 }
            ?: base.nonActionScoringBatchSize

        // --- Telemetry (Phase 3c-telemetry) ---

        val telemetryDbEnabled = parsed("MARKETDUMP_TELEMETRY_DB_ENABLED", "marketdump.telemetryDbEnabled")
            ?.let { parseBoolean("telemetryDbEnabled", it, base.telemetryDbEnabled) }
            ?: base.telemetryDbEnabled

        val telemetryRetentionInfoDays = parsed("MARKETDUMP_TELEMETRY_RETENTION_INFO_DAYS", "marketdump.telemetryRetentionInfoDays")
            ?.let { parseInt("telemetryRetentionInfoDays", it, base.telemetryRetentionInfoDays) }
            ?: base.telemetryRetentionInfoDays

        val telemetryRetentionWarnErrorDays = parsed("MARKETDUMP_TELEMETRY_RETENTION_WARN_ERROR_DAYS", "marketdump.telemetryRetentionWarnErrorDays")
            ?.let { parseInt("telemetryRetentionWarnErrorDays", it, base.telemetryRetentionWarnErrorDays) }
            ?: base.telemetryRetentionWarnErrorDays

        val telemetryAggregationFlushEvery = parsed("MARKETDUMP_TELEMETRY_AGGREGATION_FLUSH_EVERY", "marketdump.telemetryAggregationFlushEvery")
            ?.let { parseInt("telemetryAggregationFlushEvery", it, base.telemetryAggregationFlushEvery) }
            ?: base.telemetryAggregationFlushEvery

        // --- Santiment quota & soft-degrade ---
        val santimentEnabled = parsed("MARKETDUMP_SANTIMENT_ENABLED", "marketdump.santimentEnabled")
            ?.let { parseBoolean("santimentEnabled", it, base.santimentEnabled) }
            ?: base.santimentEnabled

        val santimentSoftDegradeEnabled = parsed("MARKETDUMP_SANTIMENT_SOFT_DEGRADE_ENABLED", "marketdump.santimentSoftDegradeEnabled")
            ?.let { parseBoolean("santimentSoftDegradeEnabled", it, base.santimentSoftDegradeEnabled) }
            ?: base.santimentSoftDegradeEnabled

        val santimentMonthlyQuotaLimit = parsed("MARKETDUMP_SANTIMENT_MONTHLY_QUOTA_LIMIT", "marketdump.santimentMonthlyQuotaLimit")
            ?.let { parseInt("santimentMonthlyQuotaLimit", it, base.santimentMonthlyQuotaLimit) }
            ?: base.santimentMonthlyQuotaLimit

        val santimentSoftDegradeThreshold = parsed("MARKETDUMP_SANTIMENT_SOFT_DEGRADE_THRESHOLD", "marketdump.santimentSoftDegradeThreshold")
            ?.let { parseInt("santimentSoftDegradeThreshold", it, base.santimentSoftDegradeThreshold) }
            ?: base.santimentSoftDegradeThreshold

        val santimentQuotaPressureThreshold = parsed("MARKETDUMP_SANTIMENT_QUOTA_PRESSURE_THRESHOLD", "marketdump.santimentQuotaPressureThreshold")
            ?.let { parseInt("santimentQuotaPressureThreshold", it, base.santimentQuotaPressureThreshold) }
            ?: base.santimentQuotaPressureThreshold

        // --- Worker liveness watchdog + Bybit REST HTTP timeouts (Loop 20) ---
        val workerWatchdogEnabled = parsed("MARKETDUMP_WORKER_WATCHDOG_ENABLED", "marketdump.workerWatchdogEnabled")
            ?.let { parseBoolean("workerWatchdogEnabled", it, base.workerWatchdogEnabled) }
            ?: base.workerWatchdogEnabled

        val workerWatchdogIntervalSeconds = parsed("MARKETDUMP_WORKER_WATCHDOG_INTERVAL_SECONDS", "marketdump.workerWatchdogIntervalSeconds")
            ?.let { parseLong("workerWatchdogIntervalSeconds", it, base.workerWatchdogIntervalSeconds) }
            ?.takeIf { it > 0 }
            ?: base.workerWatchdogIntervalSeconds

        val workerWatchdogExitOnStale = parsed("MARKETDUMP_WORKER_WATCHDOG_EXIT_ON_STALE", "marketdump.workerWatchdogExitOnStale")
            ?.let { parseBoolean("workerWatchdogExitOnStale", it, base.workerWatchdogExitOnStale) }
            ?: base.workerWatchdogExitOnStale

        val workerWatchdogStartupGraceSeconds = parsed("MARKETDUMP_WORKER_WATCHDOG_STARTUP_GRACE_SECONDS", "marketdump.workerWatchdogStartupGraceSeconds")
            ?.let { parseLong("workerWatchdogStartupGraceSeconds", it, base.workerWatchdogStartupGraceSeconds) }
            ?.takeIf { it >= 0 }
            ?: base.workerWatchdogStartupGraceSeconds

        val workerMonitorUrl = parsed("MARKETDUMP_WORKER_MONITOR_URL", "marketdump.workerMonitorUrl")
            ?: base.workerMonitorUrl

        val bybitHttpConnectTimeoutMillis = parsed("MARKETDUMP_BYBIT_HTTP_CONNECT_TIMEOUT_MILLIS", "marketdump.bybitHttpConnectTimeoutMillis")
            ?.let { parseLong("bybitHttpConnectTimeoutMillis", it, base.bybitHttpConnectTimeoutMillis) }
            ?.takeIf { it > 0 }
            ?: base.bybitHttpConnectTimeoutMillis

        val bybitHttpSocketTimeoutMillis = parsed("MARKETDUMP_BYBIT_HTTP_SOCKET_TIMEOUT_MILLIS", "marketdump.bybitHttpSocketTimeoutMillis")
            ?.let { parseLong("bybitHttpSocketTimeoutMillis", it, base.bybitHttpSocketTimeoutMillis) }
            ?.takeIf { it > 0 }
            ?: base.bybitHttpSocketTimeoutMillis

        val bybitHttpRequestTimeoutMillis = parsed("MARKETDUMP_BYBIT_HTTP_REQUEST_TIMEOUT_MILLIS", "marketdump.bybitHttpRequestTimeoutMillis")
            ?.let { parseLong("bybitHttpRequestTimeoutMillis", it, base.bybitHttpRequestTimeoutMillis) }
            ?.takeIf { it > 0 }
            ?: base.bybitHttpRequestTimeoutMillis

        validateSantimentQuotaConfig(
            santimentMonthlyQuotaLimit,
            santimentSoftDegradeThreshold,
            santimentQuotaPressureThreshold,
        )

        validateTradingModeConsistency(tradingMode, bybitMode)
        validateAntiWhipsawConfig(antiWhipsawEnabled, tradingMode, bybitMode)
        validateDirectionSourceConfig(directionSource, tradingMode, bybitMode)
        validateExecutionModeConfig(executionMode, tradingMode, bybitMode)

        val resolved = base.copy(
            aiDailySpendCapUsd = aiDailySpend,
            aiAnthropicThinkingEffort = aiAnthropicEffort,
            aiAnthropicMaxTokens = aiAnthropicMaxTokens,
            aiOpenAiReasoningEffort = aiOpenAiEffort,
            aiOpenAiMaxOutputTokens = aiOpenAiMaxOutputTokens,
            aiGeminiThinkingLevel = aiGeminiThinkingLevel,
            aiGeminiMaxOutputTokens = aiGeminiMaxOutputTokens,
            aiCallTimeoutSeconds = aiCallTimeout,
            calibrationDecisionsAfter = calibrationCutoff,
            operatingPhase = operatingPhase,
            tradingMode = tradingMode,
            bybitMode = bybitMode,
            healthPort = healthPort,
            healthBindHost = healthBindHost,
            analysisEnabled = analysisEnabled,
            selfCalibrationEnabled = selfCalibrationEnabled,
            minAverageConfidence = minAverageConfidence,
            minConsensusRatio = minConsensusRatio,
            analysisCycleIntervalMinutes = analysisCycleIntervalMinutes,
            minOutcomesForSelfTeaching = minOutcomesForSelfTeaching,
            maxDailyLossPercent = maxDailyLossPercent,
            maxWeeklyLossPercent = maxWeeklyLossPercent,
            cooldownMinutes = cooldownMinutes,
            outcomeOrphanHours = outcomeOrphanHours,
            outcomeOrphanFlatGraceMinutes = outcomeOrphanFlatGraceMinutes,
            maxRiskPerTradePercent = maxRiskPerTradePercent,
            maxPositionSizePercent = maxPositionSizePercent,
            reversalConfidenceThreshold = reversalConfidenceThreshold,
            antiWhipsawEnabled = antiWhipsawEnabled,
            antiWhipsawStopCountThreshold = antiWhipsawStopCountThreshold,
            antiWhipsawLookbackCycles = antiWhipsawLookbackCycles,
            antiWhipsawCooldownCycles = antiWhipsawCooldownCycles,
            directionSource = directionSource,
            trendVariant = trendVariant,
            trendMinAbsSlopePct = trendMinAbsSlopePct,
            darkTrendEvaluationEnabled = darkTrendEvaluationEnabled,
            executionMode = executionMode,
            exitBacktestEntryFeeBps = exitBacktestEntryFeeBps,
            exitBacktestTpFeeBps = exitBacktestTpFeeBps,
            exitBacktestSlFeeBps = exitBacktestSlFeeBps,
            exitAtrEnabled = exitAtrEnabled,
            exitAtrInterval = exitAtrInterval,
            exitAtrPeriod = exitAtrPeriod,
            exitAtrStopMultiplier = exitAtrStopMultiplier,
            exitRewardRiskRatio = exitRewardRiskRatio,
            exitMinStopPercent = exitMinStopPercent,
            exitMaxStopPercent = exitMaxStopPercent,
            exitAtrFallbackToFixed = exitAtrFallbackToFixed,
            exitBacktestLookbackDays = exitBacktestLookbackDays,
            exitBacktestPathInterval = exitBacktestPathInterval,
            exitBacktestFeeBps = exitBacktestFeeBps,
            exitBacktestSlippageBps = exitBacktestSlippageBps,
            nonActionScoringEnabled = nonActionScoringEnabled,
            nonActionScoringIntervalMinutes = nonActionScoringIntervalMinutes,
            nonActionScoringHorizonHours = nonActionScoringHorizonHours,
            nonActionScoringPathInterval = nonActionScoringPathInterval,
            nonActionScoringMaxAgeHours = nonActionScoringMaxAgeHours,
            nonActionScoringBatchSize = nonActionScoringBatchSize,
            telemetryDbEnabled = telemetryDbEnabled,
            telemetryRetentionInfoDays = telemetryRetentionInfoDays,
            telemetryRetentionWarnErrorDays = telemetryRetentionWarnErrorDays,
            telemetryAggregationFlushEvery = telemetryAggregationFlushEvery,
            santimentEnabled = santimentEnabled,
            santimentSoftDegradeEnabled = santimentSoftDegradeEnabled,
            santimentMonthlyQuotaLimit = santimentMonthlyQuotaLimit,
            santimentSoftDegradeThreshold = santimentSoftDegradeThreshold,
            santimentQuotaPressureThreshold = santimentQuotaPressureThreshold,
            workerWatchdogEnabled = workerWatchdogEnabled,
            workerWatchdogIntervalSeconds = workerWatchdogIntervalSeconds,
            workerWatchdogExitOnStale = workerWatchdogExitOnStale,
            workerWatchdogStartupGraceSeconds = workerWatchdogStartupGraceSeconds,
            workerMonitorUrl = workerMonitorUrl,
            bybitHttpConnectTimeoutMillis = bybitHttpConnectTimeoutMillis,
            bybitHttpSocketTimeoutMillis = bybitHttpSocketTimeoutMillis,
            bybitHttpRequestTimeoutMillis = bybitHttpRequestTimeoutMillis,
        )

        logger.info {
            "AppConfig resolved: operatingPhase=${resolved.operatingPhase}, tradingMode=${resolved.tradingMode}, " +
                "bybitMode=${resolved.bybitMode}, " +
                "aiDailySpendCapUsd=${resolved.aiDailySpendCapUsd}, " +
                "aiReasoning=anthropic:${resolved.aiAnthropicThinkingEffort}/${resolved.aiAnthropicMaxTokens}," +
                "openai:${resolved.aiOpenAiReasoningEffort}/${resolved.aiOpenAiMaxOutputTokens}," +
                "gemini:${resolved.aiGeminiThinkingLevel}/${resolved.aiGeminiMaxOutputTokens}, " +
                "aiCallTimeoutSeconds=${resolved.aiCallTimeoutSeconds}, healthPort=${resolved.healthPort}, " +
                "healthBindHost=${resolved.healthBindHost}, analysisEnabled=${resolved.analysisEnabled}, " +
                "selfCalibrationEnabled=${resolved.selfCalibrationEnabled}, " +
                "tuning=conf:${resolved.minAverageConfidence}/consensus:${"%.3f".format(resolved.minConsensusRatio)}/" +
                "cycleMin:${resolved.analysisCycleIntervalMinutes}/minOutcomes:${resolved.minOutcomesForSelfTeaching}/" +
                "cooldownMin:${resolved.cooldownMinutes}/riskPerTrade:${resolved.maxRiskPerTradePercent}/" +
                "posSize:${resolved.maxPositionSizePercent}/dailyLoss:${resolved.maxDailyLossPercent}/" +
                "weeklyLoss:${resolved.maxWeeklyLossPercent}/reversalConf:${resolved.reversalConfidenceThreshold}, " +
                "exitAtr=${resolved.exitAtrEnabled}(int:${resolved.exitAtrInterval}/stopMult:${resolved.exitAtrStopMultiplier}/rr:${resolved.exitRewardRiskRatio}/fallbackFixed:${resolved.exitAtrFallbackToFixed}), " +
                "antiWhipsaw=${resolved.antiWhipsawEnabled}(stops:${resolved.antiWhipsawStopCountThreshold}/lookback:${resolved.antiWhipsawLookbackCycles}c/cooldown:${resolved.antiWhipsawCooldownCycles}c), " +
                "directionSource=${resolved.directionSource}(variant:${resolved.trendVariant}/floor:${resolved.trendMinAbsSlopePct}/darkEval:${resolved.darkTrendEvaluationEnabled}), " +
                "executionMode=${resolved.executionMode}, " +
                "orphan=${resolved.outcomeOrphanHours}h/flatGrace=${resolved.outcomeOrphanFlatGraceMinutes}m, " +
                "calibrationDecisionsAfter=${resolved.calibrationDecisionsAfter}, " +
                "telemetryDbEnabled=${resolved.telemetryDbEnabled}, " +
                "telemetryRetentionDays=info:${resolved.telemetryRetentionInfoDays}/warnError:${resolved.telemetryRetentionWarnErrorDays}, " +
                "telemetryAggregationFlushEvery=${resolved.telemetryAggregationFlushEvery}, " +
                "santiment=enabled:${resolved.santimentEnabled}, " +
                "santimentSoftDegrade=enabled:${resolved.santimentSoftDegradeEnabled}/" +
                "monthlyLimit:${resolved.santimentMonthlyQuotaLimit}/" +
                "threshold:${resolved.santimentSoftDegradeThreshold}/" +
                "pressureAt:${resolved.santimentQuotaPressureThreshold}, " +
                "watchdog=enabled:${resolved.workerWatchdogEnabled}/interval:${resolved.workerWatchdogIntervalSeconds}s/" +
                "exitOnStale:${resolved.workerWatchdogExitOnStale}/grace:${resolved.workerWatchdogStartupGraceSeconds}s/" +
                // boolean only — the monitor URL may embed a token, so never log the value
                "monitorUrlSet:${resolved.workerMonitorUrl != null}, " +
                "bybitHttpTimeouts=connect:${resolved.bybitHttpConnectTimeoutMillis}/socket:${resolved.bybitHttpSocketTimeoutMillis}/" +
                "request:${resolved.bybitHttpRequestTimeoutMillis}ms"
        }
        return resolved
    }

    private fun validateTradingModeConsistency(tradingMode: TradingMode, bybitMode: BybitMode) {
        require(!(tradingMode == TradingMode.PAPER && bybitMode == BybitMode.PRODUCTION)) {
            "Invalid config: tradingMode=PAPER with bybitMode=PRODUCTION would route paper-labeled " +
                "orders to the real exchange. Either set MARKETDUMP_BYBIT_MODE=DEMO (with " +
                "BYBIT_DEMO_API_KEY/BYBIT_DEMO_API_SECRET), or set MARKETDUMP_TRADING_MODE=LIVE if you " +
                "intend to trade real money (with BYBIT_PROD_API_KEY/BYBIT_PROD_API_SECRET)."
        }
    }

    // Loop 25: the anti-whipsaw experiment must never enable outside paper DEMO. Fails boot with a
    // clear message (mirrors validateTradingModeConsistency) rather than silently running an
    // unmeasured restraint against a LIVE/PRODUCTION profile.
    private fun validateAntiWhipsawConfig(enabled: Boolean, tradingMode: TradingMode, bybitMode: BybitMode) {
        require(!enabled || (tradingMode == TradingMode.PAPER && bybitMode == BybitMode.DEMO)) {
            "Invalid config: MARKETDUMP_ANTI_WHIPSAW_ENABLED=true requires tradingMode=PAPER and " +
                "bybitMode=DEMO (the Loop 25 anti-whipsaw experiment is paper-only). Was " +
                "tradingMode=$tradingMode, bybitMode=$bybitMode. Set MARKETDUMP_ANTI_WHIPSAW_ENABLED=false " +
                "to run outside paper DEMO."
        }
    }

    // v2: a non-COMMITTEE direction source must never run outside paper DEMO (mirrors the
    // anti-whipsaw invariant). Boot-fails with a clear message rather than silently pointing an
    // unproven mechanical rule at a LIVE/PRODUCTION profile.
    private fun validateDirectionSourceConfig(source: DirectionSourceKind, tradingMode: TradingMode, bybitMode: BybitMode) {
        require(source == DirectionSourceKind.COMMITTEE || (tradingMode == TradingMode.PAPER && bybitMode == BybitMode.DEMO)) {
            "Invalid config: MARKETDUMP_DIRECTION_SOURCE=$source requires tradingMode=PAPER and " +
                "bybitMode=DEMO (the v2 trend direction source is paper-only until promoted). Was " +
                "tradingMode=$tradingMode, bybitMode=$bybitMode. Set MARKETDUMP_DIRECTION_SOURCE=COMMITTEE " +
                "to run outside paper DEMO."
        }
    }

    // v2: same invariant for a non-MARKET execution mode (the maker-first machinery is Increment 2;
    // until it ships the flag only stamps decisions, but the rail is enforced from day one).
    private fun validateExecutionModeConfig(mode: ExecutionMode, tradingMode: TradingMode, bybitMode: BybitMode) {
        require(mode == ExecutionMode.MARKET || (tradingMode == TradingMode.PAPER && bybitMode == BybitMode.DEMO)) {
            "Invalid config: MARKETDUMP_EXECUTION_MODE=$mode requires tradingMode=PAPER and " +
                "bybitMode=DEMO (maker-first execution is paper-only until promoted). Was " +
                "tradingMode=$tradingMode, bybitMode=$bybitMode. Set MARKETDUMP_EXECUTION_MODE=MARKET " +
                "to run outside paper DEMO."
        }
    }

    private fun validateSantimentQuotaConfig(
        monthlyLimit: Int,
        softDegradeThreshold: Int,
        pressureThreshold: Int,
    ) {
        require(monthlyLimit > 0) {
            "santimentMonthlyQuotaLimit must be > 0, got $monthlyLimit"
        }
        require(softDegradeThreshold in 0..monthlyLimit) {
            "santimentSoftDegradeThreshold must be in 0..$monthlyLimit, got $softDegradeThreshold"
        }
        require(pressureThreshold in 0..monthlyLimit) {
            "santimentQuotaPressureThreshold must be in 0..$monthlyLimit, got $pressureThreshold"
        }
    }
}
