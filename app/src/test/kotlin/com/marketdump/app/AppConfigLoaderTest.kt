package com.marketdump.app

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class AppConfigLoaderTest {

    @Test
    fun `no overrides returns default`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(AppConfig.DEFAULT.aiDailySpendCapUsd, cfg.aiDailySpendCapUsd)
        assertEquals(AppConfig.DEFAULT.healthPort, cfg.healthPort)
        assertEquals(AppConfig.DEFAULT.healthBindHost, cfg.healthBindHost)
    }

    @Test
    fun `nonAction scoring knobs default when env absent`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(AppConfig.DEFAULT.nonActionScoringEnabled, cfg.nonActionScoringEnabled)
        assertEquals(AppConfig.DEFAULT.nonActionScoringIntervalMinutes, cfg.nonActionScoringIntervalMinutes)
        assertEquals(AppConfig.DEFAULT.nonActionScoringHorizonHours, cfg.nonActionScoringHorizonHours)
        assertEquals(AppConfig.DEFAULT.nonActionScoringPathInterval, cfg.nonActionScoringPathInterval)
        assertEquals(AppConfig.DEFAULT.nonActionScoringMaxAgeHours, cfg.nonActionScoringMaxAgeHours)
        assertEquals(AppConfig.DEFAULT.nonActionScoringBatchSize, cfg.nonActionScoringBatchSize)
    }

    @Test
    fun `nonAction scoring knobs apply from env`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_NONACTION_SCORING_ENABLED" to "false",
                "MARKETDUMP_NONACTION_SCORING_INTERVAL_MINUTES" to "15",
                "MARKETDUMP_NONACTION_SCORING_HORIZON_HOURS" to "4.5",
                "MARKETDUMP_NONACTION_SCORING_PATH_INTERVAL" to "15",
                "MARKETDUMP_NONACTION_SCORING_MAX_AGE_HOURS" to "240",
                "MARKETDUMP_NONACTION_SCORING_BATCH_SIZE" to "50",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(false, cfg.nonActionScoringEnabled)
        assertEquals(15L, cfg.nonActionScoringIntervalMinutes)
        assertEquals(4.5, cfg.nonActionScoringHorizonHours)
        assertEquals("15", cfg.nonActionScoringPathInterval)
        assertEquals(240.0, cfg.nonActionScoringMaxAgeHours)
        assertEquals(50, cfg.nonActionScoringBatchSize)
    }

    @Test
    fun `nonAction scoring malformed batch size falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_NONACTION_SCORING_BATCH_SIZE" to "not-an-int"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.nonActionScoringBatchSize, cfg.nonActionScoringBatchSize)
    }

    @Test
    fun `nonAction scoring rejects an overlong forward window at boot`() {
        // 100h horizon at a 5-minute path interval ⇒ ~1200 candles > the 1000 page cap ⇒ reject (no silent truncation).
        assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(
                env = mapOf(
                    "MARKETDUMP_NONACTION_SCORING_HORIZON_HOURS" to "100",
                    "MARKETDUMP_NONACTION_SCORING_PATH_INTERVAL" to "5",
                ),
                sysProps = emptyMap(),
            )
        }
    }

    @Test
    fun `orphan flat-grace defaults when env absent`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(10L, cfg.outcomeOrphanFlatGraceMinutes)
    }

    @Test
    fun `orphan flat-grace applies from env`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_OUTCOME_ORPHAN_FLAT_GRACE_MINUTES" to "25"),
            sysProps = emptyMap(),
        )
        assertEquals(25L, cfg.outcomeOrphanFlatGraceMinutes)
    }

    @Test
    fun `orphan flat-grace zero is accepted as the legacy kill-switch`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_OUTCOME_ORPHAN_FLAT_GRACE_MINUTES" to "0"),
            sysProps = emptyMap(),
        )
        assertEquals(0L, cfg.outcomeOrphanFlatGraceMinutes)
    }

    @Test
    fun `orphan flat-grace malformed falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_OUTCOME_ORPHAN_FLAT_GRACE_MINUTES" to "soon"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.outcomeOrphanFlatGraceMinutes, cfg.outcomeOrphanFlatGraceMinutes)
    }

    @Test
    fun `orphan flat-grace negative falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_OUTCOME_ORPHAN_FLAT_GRACE_MINUTES" to "-5"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.outcomeOrphanFlatGraceMinutes, cfg.outcomeOrphanFlatGraceMinutes)
    }

    @Test
    fun `env var takes precedence over sysprop`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "25"),
            sysProps = mapOf("marketdump.aiDailySpendCapUsd" to "99"),
        )
        assertEquals(25.0, cfg.aiDailySpendCapUsd)
    }

    @Test
    fun `sysprop used when env var absent`() {
        val cfg = AppConfigLoader.load(
            env = emptyMap(),
            sysProps = mapOf("marketdump.aiDailySpendCapUsd" to "7.5"),
        )
        assertEquals(7.5, cfg.aiDailySpendCapUsd)
    }

    @Test
    fun `malformed double falls back to default`() {
        // Generic parseDouble semantics (warn-and-fallback) — pinned on a non-spend-cap knob;
        // the spend cap is strict fail-closed since Loop 38 (see the dedicated tests below).
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_MAX_DAILY_LOSS_PERCENT" to "not-a-number"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.maxDailyLossPercent, cfg.maxDailyLossPercent)
    }

    @Test
    fun `spend cap zero is a valid deliberate flat-park value`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "0"),
            sysProps = emptyMap(),
        )
        assertEquals(0.0, cfg.aiDailySpendCapUsd)
    }

    @Test
    fun `spend cap malformed value fails boot instead of restoring the default`() {
        // Loop 38 fail-closed: a typo must never warn-and-fall-back to $30 and resume spending.
        assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "0O"), sysProps = emptyMap())
        }
    }

    @Test
    fun `spend cap NaN fails boot - NaN parses as a Double and defeats the spent-gte-cap gate`() {
        assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "NaN"), sysProps = emptyMap())
        }
    }

    @Test
    fun `spend cap negative and infinite values fail boot`() {
        assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "-1"), sysProps = emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "Infinity"), sysProps = emptyMap())
        }
    }

    @Test
    fun `spend cap strict parse keeps env-over-sysprop precedence`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_DAILY_SPEND_CAP_USD" to "0"),
            sysProps = mapOf("marketdump.aiDailySpendCapUsd" to "99"),
        )
        assertEquals(0.0, cfg.aiDailySpendCapUsd)
    }

    @Test
    fun `malformed int falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_HEALTH_PORT" to "NaN"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.healthPort, cfg.healthPort)
    }

    @Test
    fun `malformed boolean falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_ANALYSIS_ENABLED" to "maybe"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.analysisEnabled, cfg.analysisEnabled)
    }

    @Test
    fun `unknown enum falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_OPERATING_PHASE" to "INVALID"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.operatingPhase, cfg.operatingPhase)
    }

    @Test
    fun `valid enum override is applied`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_OPERATING_PHASE" to "SUPERVISED_LIVE",
                "MARKETDUMP_TRADING_MODE" to "LIVE",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(OperatingPhase.SUPERVISED_LIVE, cfg.operatingPhase)
        assertEquals(TradingMode.LIVE, cfg.tradingMode)
    }

    @Test
    fun `bybitMode defaults when env absent`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(AppConfig.DEFAULT.bybitMode, cfg.bybitMode)
    }

    @Test
    fun `bybitMode env override is applied`() {
        val cfg = AppConfigLoader.load(
            // LIVE trading required alongside PRODUCTION bybit (paper-safety validator).
            env = mapOf(
                "MARKETDUMP_BYBIT_MODE" to "PRODUCTION",
                "MARKETDUMP_TRADING_MODE" to "LIVE",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(BybitMode.PRODUCTION, cfg.bybitMode)
    }

    @Test
    fun `bybitMode unknown value falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_BYBIT_MODE" to "STAGING"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.bybitMode, cfg.bybitMode)
    }

    @Test
    fun `PAPER tradingMode with PRODUCTION bybitMode is rejected at load`() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(
                env = mapOf(
                    "MARKETDUMP_TRADING_MODE" to "PAPER",
                    "MARKETDUMP_BYBIT_MODE" to "PRODUCTION",
                ),
                sysProps = emptyMap(),
            )
        }
        val msg = ex.message.orEmpty()
        assertTrue(msg.contains("PAPER"), "expected message to mention PAPER, got: $msg")
        assertTrue(msg.contains("PRODUCTION"), "expected message to mention PRODUCTION, got: $msg")
        assertTrue(
            msg.contains("MARKETDUMP_BYBIT_MODE") || msg.contains("MARKETDUMP_TRADING_MODE"),
            "expected message to name at least one env var, got: $msg",
        )
    }

    @Test
    fun `PAPER tradingMode with DEMO bybitMode loads cleanly`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_TRADING_MODE" to "PAPER",
                "MARKETDUMP_BYBIT_MODE" to "DEMO",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(TradingMode.PAPER, cfg.tradingMode)
        assertEquals(BybitMode.DEMO, cfg.bybitMode)
    }

    @Test
    fun `LIVE tradingMode with PRODUCTION bybitMode loads cleanly`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_TRADING_MODE" to "LIVE",
                "MARKETDUMP_BYBIT_MODE" to "PRODUCTION",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(TradingMode.LIVE, cfg.tradingMode)
        assertEquals(BybitMode.PRODUCTION, cfg.bybitMode)
    }

    // --- Anti-whipsaw restraint (Loop 25) ---

    @Test
    fun `anti-whipsaw knobs default when env absent`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(AppConfig.DEFAULT.antiWhipsawEnabled, cfg.antiWhipsawEnabled)
        assertEquals(AppConfig.DEFAULT.antiWhipsawStopCountThreshold, cfg.antiWhipsawStopCountThreshold)
        assertEquals(AppConfig.DEFAULT.antiWhipsawLookbackCycles, cfg.antiWhipsawLookbackCycles)
        assertEquals(AppConfig.DEFAULT.antiWhipsawCooldownCycles, cfg.antiWhipsawCooldownCycles)
    }

    @Test
    fun `anti-whipsaw knobs apply from env (PAPER+DEMO)`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_ANTI_WHIPSAW_ENABLED" to "true",
                "MARKETDUMP_ANTI_WHIPSAW_STOP_COUNT_THRESHOLD" to "4",
                "MARKETDUMP_ANTI_WHIPSAW_LOOKBACK_CYCLES" to "6",
                "MARKETDUMP_ANTI_WHIPSAW_COOLDOWN_CYCLES" to "3",
                // default tradingMode=PAPER + bybitMode=DEMO satisfy the paper-only invariant
            ),
            sysProps = emptyMap(),
        )
        assertTrue(cfg.antiWhipsawEnabled)
        assertEquals(4, cfg.antiWhipsawStopCountThreshold)
        assertEquals(6, cfg.antiWhipsawLookbackCycles)
        assertEquals(3, cfg.antiWhipsawCooldownCycles)
    }

    @Test
    fun `anti-whipsaw out-of-range cycle value falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_ANTI_WHIPSAW_COOLDOWN_CYCLES" to "0"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.antiWhipsawCooldownCycles, cfg.antiWhipsawCooldownCycles)
    }

    @Test
    fun `anti-whipsaw enabled outside PAPER+DEMO is rejected at load`() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            AppConfigLoader.load(
                env = mapOf(
                    "MARKETDUMP_ANTI_WHIPSAW_ENABLED" to "true",
                    "MARKETDUMP_TRADING_MODE" to "LIVE", // LIVE+DEMO passes mode-consistency, fails anti-whipsaw
                ),
                sysProps = emptyMap(),
            )
        }
        val msg = ex.message.orEmpty()
        assertTrue(msg.contains("ANTI_WHIPSAW", ignoreCase = true), "expected message to name the flag, got: $msg")
    }

    @Test
    fun `anti-whipsaw enabled with PAPER+DEMO loads cleanly`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_ANTI_WHIPSAW_ENABLED" to "true",
                "MARKETDUMP_TRADING_MODE" to "PAPER",
                "MARKETDUMP_BYBIT_MODE" to "DEMO",
            ),
            sysProps = emptyMap(),
        )
        assertTrue(cfg.antiWhipsawEnabled)
    }

    @Test
    fun `ISO-8601 instant override parses correctly`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_CALIBRATION_DECISIONS_AFTER" to "2026-04-19T00:00:00Z"),
            sysProps = emptyMap(),
        )
        assertEquals(Instant.parse("2026-04-19T00:00:00Z"), cfg.calibrationDecisionsAfter)
    }

    @Test
    fun `malformed instant falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_CALIBRATION_DECISIONS_AFTER" to "yesterday"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.calibrationDecisionsAfter, cfg.calibrationDecisionsAfter)
    }

    @Test
    fun `boolean accepts common truthy and falsy values`() {
        val trueValues = listOf("true", "TRUE", "1", "yes", "on")
        val falseValues = listOf("false", "FALSE", "0", "no", "off")
        for (v in trueValues) {
            val cfg = AppConfigLoader.load(
                env = mapOf("MARKETDUMP_ANALYSIS_ENABLED" to v),
                sysProps = emptyMap(),
            )
            assertEquals(true, cfg.analysisEnabled, "value '$v' should parse true")
        }
        for (v in falseValues) {
            val cfg = AppConfigLoader.load(
                env = mapOf("MARKETDUMP_ANALYSIS_ENABLED" to v),
                sysProps = emptyMap(),
            )
            assertEquals(false, cfg.analysisEnabled, "value '$v' should parse false")
        }
    }

    @Test
    fun `bind host override accepts any string`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_HEALTH_BIND_HOST" to "0.0.0.0"),
            sysProps = emptyMap(),
        )
        assertEquals("0.0.0.0", cfg.healthBindHost)
    }

    @Test
    fun `default daily spend cap is 30`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(30.0, cfg.aiDailySpendCapUsd)
    }

    @Test
    fun `AI reasoning knobs apply from env`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_AI_ANTHROPIC_THINKING_EFFORT" to "max",
                "MARKETDUMP_AI_OPENAI_REASONING_EFFORT" to "xhigh",
                "MARKETDUMP_AI_GEMINI_THINKING_LEVEL" to "medium",
                "MARKETDUMP_AI_CALL_TIMEOUT_SECONDS" to "240",
            ),
            sysProps = emptyMap(),
        )
        assertEquals("max", cfg.aiAnthropicThinkingEffort)
        assertEquals("xhigh", cfg.aiOpenAiReasoningEffort)
        assertEquals("medium", cfg.aiGeminiThinkingLevel)
        assertEquals(240L, cfg.aiCallTimeoutSeconds)
    }

    @Test
    fun `unknown AI effort falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_ANTHROPIC_THINKING_EFFORT" to "turbo"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.aiAnthropicThinkingEffort, cfg.aiAnthropicThinkingEffort)
    }

    @Test
    fun `Gemini max output tokens clamps to model cap`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_GEMINI_MAX_OUTPUT_TOKENS" to "128000"),
            sysProps = emptyMap(),
        )
        assertEquals(65_536, cfg.aiGeminiMaxOutputTokens)
    }

    @Test
    fun `Anthropic max tokens clamps to model cap`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_AI_ANTHROPIC_MAX_TOKENS" to "999999"),
            sysProps = emptyMap(),
        )
        assertEquals(128_000, cfg.aiAnthropicMaxTokens)
    }

    @Test
    fun `strategy tuning knobs apply from env`() {
        val cfg = AppConfigLoader.load(
            env = mapOf(
                "MARKETDUMP_MIN_AVERAGE_CONFIDENCE" to "0.55",
                "MARKETDUMP_MIN_CONSENSUS_RATIO" to "0.5",
                "MARKETDUMP_ANALYSIS_CYCLE_INTERVAL_MINUTES" to "60",
                "MARKETDUMP_MIN_OUTCOMES_FOR_SELF_TEACHING" to "20",
                "MARKETDUMP_MAX_DAILY_LOSS_PERCENT" to "4.0",
                "MARKETDUMP_MAX_WEEKLY_LOSS_PERCENT" to "8.0",
                "MARKETDUMP_COOLDOWN_MINUTES" to "30",
                "MARKETDUMP_MAX_RISK_PER_TRADE_PERCENT" to "0.5",
                "MARKETDUMP_MAX_POSITION_SIZE_PERCENT" to "3.0",
                "MARKETDUMP_REVERSAL_CONFIDENCE_THRESHOLD" to "0.8",
            ),
            sysProps = emptyMap(),
        )
        assertEquals(0.55, cfg.minAverageConfidence)
        assertEquals(0.5, cfg.minConsensusRatio)
        assertEquals(60L, cfg.analysisCycleIntervalMinutes)
        assertEquals(20, cfg.minOutcomesForSelfTeaching)
        assertEquals(4.0, cfg.maxDailyLossPercent)
        assertEquals(8.0, cfg.maxWeeklyLossPercent)
        assertEquals(30L, cfg.cooldownMinutes)
        assertEquals(0.5, cfg.maxRiskPerTradePercent)
        assertEquals(3.0, cfg.maxPositionSizePercent)
        assertEquals(0.8, cfg.reversalConfidenceThreshold)
    }

    @Test
    fun `strategy tuning knobs default when env absent (no behavior change)`() {
        val cfg = AppConfigLoader.load(env = emptyMap(), sysProps = emptyMap())
        assertEquals(AppConfig.DEFAULT.minAverageConfidence, cfg.minAverageConfidence)
        assertEquals(AppConfig.DEFAULT.minConsensusRatio, cfg.minConsensusRatio)
        assertEquals(AppConfig.DEFAULT.analysisCycleIntervalMinutes, cfg.analysisCycleIntervalMinutes)
        assertEquals(AppConfig.DEFAULT.minOutcomesForSelfTeaching, cfg.minOutcomesForSelfTeaching)
        assertEquals(AppConfig.DEFAULT.maxRiskPerTradePercent, cfg.maxRiskPerTradePercent)
        assertEquals(AppConfig.DEFAULT.cooldownMinutes, cfg.cooldownMinutes)
    }

    @Test
    fun `malformed tuning knob falls back to default`() {
        val cfg = AppConfigLoader.load(
            env = mapOf("MARKETDUMP_MIN_AVERAGE_CONFIDENCE" to "high"),
            sysProps = emptyMap(),
        )
        assertEquals(AppConfig.DEFAULT.minAverageConfidence, cfg.minAverageConfidence)
    }
}
