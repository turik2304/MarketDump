package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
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

        val aiDailySpend = parsed("MARKETDUMP_AI_DAILY_SPEND_CAP_USD", "marketdump.aiDailySpendCapUsd")
            ?.let { parseDouble("aiDailySpendCapUsd", it, base.aiDailySpendCapUsd) }
            ?: base.aiDailySpendCapUsd

        val calibrationCutoff = parsed("MARKETDUMP_CALIBRATION_DECISIONS_AFTER", "marketdump.calibrationDecisionsAfter")
            ?.let { parseInstant("calibrationDecisionsAfter", it, base.calibrationDecisionsAfter) }
            ?: base.calibrationDecisionsAfter

        val operatingPhase = parsed("MARKETDUMP_OPERATING_PHASE", "marketdump.operatingPhase")
            ?.let { parseEnum("operatingPhase", it, OperatingPhase.entries.toTypedArray(), base.operatingPhase) }
            ?: base.operatingPhase

        val tradingMode = parsed("MARKETDUMP_TRADING_MODE", "marketdump.tradingMode")
            ?.let { parseEnum("tradingMode", it, TradingMode.entries.toTypedArray(), base.tradingMode) }
            ?: base.tradingMode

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

        val resolved = base.copy(
            aiDailySpendCapUsd = aiDailySpend,
            calibrationDecisionsAfter = calibrationCutoff,
            operatingPhase = operatingPhase,
            tradingMode = tradingMode,
            healthPort = healthPort,
            healthBindHost = healthBindHost,
            analysisEnabled = analysisEnabled,
            selfCalibrationEnabled = selfCalibrationEnabled,
        )

        logger.info {
            "AppConfig resolved: operatingPhase=${resolved.operatingPhase}, tradingMode=${resolved.tradingMode}, " +
                "aiDailySpendCapUsd=${resolved.aiDailySpendCapUsd}, healthPort=${resolved.healthPort}, " +
                "healthBindHost=${resolved.healthBindHost}, analysisEnabled=${resolved.analysisEnabled}, " +
                "selfCalibrationEnabled=${resolved.selfCalibrationEnabled}, " +
                "calibrationDecisionsAfter=${resolved.calibrationDecisionsAfter}"
        }
        return resolved
    }
}
