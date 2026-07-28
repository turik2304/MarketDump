package com.marketdump.core.config

import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.ExecutionMode
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
import com.marketdump.core.model.TrendVariant
import kotlin.math.ceil
import kotlin.time.Duration.Companion.hours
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

    // --- Anti-whipsaw restraint (Loop 25, flag-gated; OFF by default → no behavior change) ---
    // Loss-clustering circuit breaker + per-symbol post-STOP_LOSS cooldown — the Freqtrade
    // StoplossGuard + CooldownPeriod pattern. Gates OPENs only; never touches the frozen ATR exit
    // geometry (ADR-006 §4.1) or closes. Windows are expressed in analysis cycles → wall-clock =
    // analysisCycleIntervalMinutes × cycles, so they track the deployed cadence automatically.
    // Enabling is paper-DEMO-only (enforced in AppConfigLoader.validateAntiWhipsawConfig).
    val antiWhipsawEnabled: Boolean = false,
    val antiWhipsawStopCountThreshold: Int = 3,  // # STOP_LOSS within the lookback that trips the global halt
    val antiWhipsawLookbackCycles: Int = 4,      // rolling cluster window, in cycles
    val antiWhipsawCooldownCycles: Int = 2,      // halt + per-symbol re-entry block duration, in cycles

    // --- v2 direction source (Increment 1; COMMITTEE default = v1 behavior unchanged) ---
    // Selecting TREND replaces the 3-LLM committee with the mechanical 4h-slope rule and removes
    // AI providers from the trade path entirely. PAPER+DEMO-only while non-default (enforced in
    // AppConfigLoader.validateDirectionSourceConfig). Variant + slope floor are FROZEN by the
    // offline Gate-B sweep before any flip; the floor doubles as the trend source's reversal bar.
    val directionSource: DirectionSourceKind = DirectionSourceKind.COMMITTEE,
    val trendVariant: TrendVariant = TrendVariant.FOUR_HOUR,
    val trendMinAbsSlopePct: Double = 0.0,
    // Dark evaluation: write one direction_evaluations row per (cycle, symbol) for BOTH sources
    // every cycle, regardless of which one trades — accumulates the provider-free population the
    // Gate-B sweep needs, at zero live effect.
    val darkTrendEvaluationEnabled: Boolean = true,

    // --- v2 execution mode (Increment 2 machinery; enum landed early for stamps + boot validation).
    // MAKER_FIRST currently only stamps decisions — the executor routes MARKET until the
    // post-only state machine ships. PAPER+DEMO-only while non-default. ---
    val executionMode: ExecutionMode = ExecutionMode.MARKET,

    // --- Adaptive (ATR) exits (C.P0, flag-gated; OFF by default → fixed +3% TP / 20% SL unchanged) ---
    // When enabled, SL/TP are derived from candle ATR instead of the fixed ratios. Enable ONLY in
    // DEMO/paper after the ExitRuleBacktestRunner pre-check shows the ATR rule beats fixed (+EV).
    val exitAtrEnabled: Boolean = false,
    val exitAtrInterval: String = "60",          // exchange interval code for ATR candles
    val exitAtrPeriod: Int = 14,                 // ATR lookback (needs >= period+1 confirmed candles)
    val exitAtrStopMultiplier: Double = 1.25,    // SL distance = ATR% * this multiplier
    val exitRewardRiskRatio: Double = 1.6,       // TP distance = SL distance * this (reward:risk)
    val exitMinStopPercent: Double = 0.8,        // clamp floor for SL distance (% of entry)
    val exitMaxStopPercent: Double = 8.0,        // clamp ceiling for SL distance (% of entry)
    val exitAtrFallbackToFixed: Boolean = false, // when enabled+ATR unavailable: false→NoAction, true→fixed
    // ExitRuleBacktestRunner pre-check tuning:
    val exitBacktestLookbackDays: Int = 21,
    val exitBacktestPathInterval: String = "5",  // finer interval for TP/SL touch detection
    val exitBacktestFeeBps: Double = 5.5,        // legacy single taker fee (bps/leg); still the default for the split below
    val exitBacktestSlippageBps: Double = 2.0,
    // v2 outcome-aware cost split (ExitKind-selected). NULL = follow exitBacktestFeeBps — resolved
    // at USE time (ExitRuleBacktestRunner.netPnlPercent), so `.copy(exitBacktestFeeBps = x)` still
    // moves all three legs and the v1 model stays BYTE-IDENTICAL (entry+exit = 2 × feeBps). The
    // maker-v2 sweep sets entry/TP to the maker fee (2.0) and keeps SL taker; UNRESOLVED/REVERSAL
    // legs are costed taker, conservatively (they exit via market orders).
    val exitBacktestEntryFeeBps: Double? = null,
    val exitBacktestTpFeeBps: Double? = null,
    val exitBacktestSlFeeBps: Double? = null,

    // --- NonAction counterfactual scoring / OPE-lite (B.P0′, eval-only — NO trading/exit/gate change) ---
    // A periodic worker scores rejected NoAction rows by simulating the would-be trade under the production
    // exit policy (reuses the backtest simulator) over real forward klines, then backfills
    // non_actions.hypothetical_outcome_percent + reviewed_at. Reads klines + writes non_actions only.
    val nonActionScoringEnabled: Boolean = true,
    val nonActionScoringIntervalMinutes: Long = 30,
    val nonActionScoringHorizonHours: Double = 6.0,   // forward evaluation window (coarse, fixed)
    val nonActionScoringPathInterval: String = "5",   // kline interval for the forward TP/SL walk (numeric minute code)
    val nonActionScoringMaxAgeHours: Double = 168.0,  // backlog reach — don't score rows older than this (7d)
    val nonActionScoringBatchSize: Int = 25,          // rows scored per cycle (~2 kline reads each)

    // --- Self-teaching bounds (ADR-001 §11.5) ---
    val minOutcomesForSelfTeaching: Int = 50,
    val maxCalibrationDriftPercent: Double = 30.0,
    val maxCalibrationAdjustmentPerCycle: Double = 0.15,
    val calibrationWindowDays: Int = 90,
    val selfCalibrationEnabled: Boolean = true,

    // --- Analysis cycle (ADR-001 §7.4) ---
    val analysisCycleIntervalMinutes: Long = 240,
    val analysisEnabled: Boolean = true,
    // Warm-up delay before the FIRST analysis cycle so the WS market-data feed accumulates a
    // meaningful tick window first (a cold-start cycle otherwise runs on ~seconds of data and
    // the models flag "limited/stale window"). Negligible vs the cycle interval; 0 disables.
    val analysisStartupWarmupMinutes: Long = 2,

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
    // Confirmed-flat grace before a TRUE-ORPHAN terminal close: Bybit surfaces fresh closed-pnl rows
    // seconds late, so closing on the FIRST flat tick can drop a real outcome (2026-06-10 incident).
    // 0 = legacy immediate close (env kill-switch).
    val outcomeOrphanFlatGraceMinutes: Long = 10,
    val reconcileDecisionsAfter: Instant? = null,

    // --- AI provider rollout (Phase 2b) ---
    // Reasoning is configured per vendor at tuned-max effort/level (verified vendor contracts,
    // 2026-05-28). Max-token fields cap the WHOLE output (reasoning/thinking + visible text), so
    // they are sized large to avoid truncation; Gemini's cap is its 65_536 model maximum.
    val aiDailySpendCapUsd: Double = 30.0,
    val calibrationDecisionsAfter: Instant? = null,
    val aiAnthropicThinkingEffort: String = "xhigh",   // low|medium|high|xhigh|max
    val aiAnthropicMaxTokens: Int = 128_000,           // <= 128_000 (thinking + text)
    val aiOpenAiReasoningEffort: String = "high",      // none|low|medium|high|xhigh
    val aiOpenAiMaxOutputTokens: Int = 128_000,        // <= 128_000 (reasoning + output)
    val aiGeminiThinkingLevel: String = "high",        // minimal|low|medium|high (high = max)
    val aiGeminiMaxOutputTokens: Int = 65_536,         // <= 65_536 (Gemini model cap)
    val aiCallTimeoutSeconds: Long = 300,

    // --- Ops / runtime hardening (Phase 3b-ops) ---
    val healthPort: Int = 8081,
    val healthBindHost: String = "127.0.0.1",

    // --- Worker liveness watchdog (Loop 20 — supervision / self-heal after the 2026-06-04 silent-wedge) ---
    val workerWatchdogEnabled: Boolean = true,
    val workerWatchdogIntervalSeconds: Long = 60,
    val workerWatchdogExitOnStale: Boolean = true,
    val workerWatchdogStartupGraceSeconds: Long = 300, // grace ≥ analysis warmup; never exitProcess during the initial grace
    val workerMonitorUrl: String? = null,              // optional external dead-man's-switch ping target (off when null)

    // --- Bybit REST HTTP timeouts (Loop 20 — were unset → CIO default surfaced as 'connect_timeout=unknown ms') ---
    val bybitHttpConnectTimeoutMillis: Long = 15_000,
    val bybitHttpSocketTimeoutMillis: Long = 30_000,
    val bybitHttpRequestTimeoutMillis: Long = 60_000,

    // --- Telemetry (Phase 3c-telemetry) ---
    val telemetryDbEnabled: Boolean = true,
    val telemetryRetentionInfoDays: Int = 30,
    val telemetryRetentionWarnErrorDays: Int = 90,
    val telemetryAggregationFlushEvery: Int = 100,

    // --- Santiment quota & soft-degrade ---
    /**
     * Master gate for the Santiment integration (v2 hygiene, ships dark = true). false = the CLEAN
     * polling gate (ledger §"Santiment / AI-consensus challenge"): the collector is never registered,
     * the context builder issues NO on-chain query (stored history stays but becomes invisible — no
     * zombie stale rows feeding prompts), and on-chain data cannot satisfy hasMarketData. Flip only
     * per the recorded sequencing (Flip-1 + 1wk decision point).
     */
    val santimentEnabled: Boolean = true,
    // Defaults match Sanbase Max ($249/mo). Bump santimentMonthlyQuotaLimit to
    // 1_200_000 (and thresholds proportionally) when upgrading to Business Max.
    val santimentSoftDegradeEnabled: Boolean = true,
    val santimentMonthlyQuotaLimit: Int = 80_000,
    val santimentSoftDegradeThreshold: Int = 70_000,
    val santimentQuotaPressureThreshold: Int = 10_000,
) {
    init {
        // FAIL-CLOSED spend cap (Loop 38 flat-park): 0 is the deliberate committee-off switch; a
        // non-finite value must fail boot — NaN silently defeats the `spent >= cap` gate (always
        // false) and would resume spending with no other signal. Negative is nonsensical config.
        require(aiDailySpendCapUsd.isFinite() && aiDailySpendCapUsd >= 0.0) {
            "aiDailySpendCapUsd must be finite and >= 0 (0 = deliberate committee-off flat-park), was $aiDailySpendCapUsd"
        }
        require(outcomeOrphanHours > 0) { "outcomeOrphanHours must be > 0, was $outcomeOrphanHours" }
        require(outcomeOrphanFlatGraceMinutes >= 0) {
            "outcomeOrphanFlatGraceMinutes must be >= 0, was $outcomeOrphanFlatGraceMinutes"
        }
        require(nonActionScoringIntervalMinutes > 0) { "nonActionScoringIntervalMinutes must be > 0, was $nonActionScoringIntervalMinutes" }
        require(nonActionScoringHorizonHours > 0) { "nonActionScoringHorizonHours must be > 0, was $nonActionScoringHorizonHours" }
        require(nonActionScoringMaxAgeHours >= nonActionScoringHorizonHours) {
            "nonActionScoringMaxAgeHours ($nonActionScoringMaxAgeHours) must be >= nonActionScoringHorizonHours ($nonActionScoringHorizonHours)"
        }
        require(nonActionScoringBatchSize > 0) { "nonActionScoringBatchSize must be > 0, was $nonActionScoringBatchSize" }
        require((nonActionScoringPathInterval.toLongOrNull() ?: 0L) > 0L) {
            "nonActionScoringPathInterval must be a positive numeric minute code, was '$nonActionScoringPathInterval'"
        }
        // The forward path must fit one KlineProvider page (1000) so it is NEVER silently truncated (would drop
        // early candles and mis-score the touch). Reject overlong windows at boot rather than capping (B.P0′).
        // Mirror NonActionScoringWorker's EXACT ms-precision computation so init and the worker never disagree
        // (a minute-floored estimate could pass init while the worker rounds up to 1001 and truncates).
        val nonActionPathIntervalMs = (nonActionScoringPathInterval.toLongOrNull() ?: 1L) * 60_000L
        val nonActionHorizonMs = nonActionScoringHorizonHours.hours.inWholeMilliseconds
        val nonActionPathCandlesNeeded = ceil(nonActionHorizonMs.toDouble() / nonActionPathIntervalMs).toInt() + 5
        require(nonActionPathCandlesNeeded <= 1000) {
            "nonActionScoring forward window needs $nonActionPathCandlesNeeded path candles (> 1000 page cap): " +
                "raise nonActionScoringPathInterval or lower nonActionScoringHorizonHours"
        }
        // --- Worker watchdog + Bybit timeouts (Loop 20) ---
        require(workerWatchdogIntervalSeconds > 0) { "workerWatchdogIntervalSeconds must be > 0, was $workerWatchdogIntervalSeconds" }
        require(workerWatchdogStartupGraceSeconds >= 0) { "workerWatchdogStartupGraceSeconds must be >= 0, was $workerWatchdogStartupGraceSeconds" }
        require(bybitHttpConnectTimeoutMillis > 0) { "bybitHttpConnectTimeoutMillis must be > 0, was $bybitHttpConnectTimeoutMillis" }
        require(bybitHttpSocketTimeoutMillis > 0) { "bybitHttpSocketTimeoutMillis must be > 0, was $bybitHttpSocketTimeoutMillis" }
        require(bybitHttpRequestTimeoutMillis > 0) { "bybitHttpRequestTimeoutMillis must be > 0, was $bybitHttpRequestTimeoutMillis" }
        // --- Anti-whipsaw restraint (Loop 25). Range belt-and-suspenders; the loader's
        // .takeIf{>0} keeps a bad operator value from reaching here, and the paper-DEMO-only
        // invariant is enforced in AppConfigLoader.validateAntiWhipsawConfig (clear boot-fail). ---
        require(antiWhipsawStopCountThreshold > 0) { "antiWhipsawStopCountThreshold must be > 0, was $antiWhipsawStopCountThreshold" }
        require(antiWhipsawLookbackCycles > 0) { "antiWhipsawLookbackCycles must be > 0, was $antiWhipsawLookbackCycles" }
        require(antiWhipsawCooldownCycles > 0) { "antiWhipsawCooldownCycles must be > 0, was $antiWhipsawCooldownCycles" }
        // --- v2 direction source / execution mode (range checks; the PAPER+DEMO-only invariant for
        // non-default modes is enforced in AppConfigLoader with a clear boot-fail message). ---
        require(trendMinAbsSlopePct >= 0.0) { "trendMinAbsSlopePct must be >= 0, was $trendMinAbsSlopePct" }
        require(exitBacktestEntryFeeBps == null || exitBacktestEntryFeeBps >= 0.0) { "exitBacktestEntryFeeBps must be >= 0, was $exitBacktestEntryFeeBps" }
        require(exitBacktestTpFeeBps == null || exitBacktestTpFeeBps >= 0.0) { "exitBacktestTpFeeBps must be >= 0, was $exitBacktestTpFeeBps" }
        require(exitBacktestSlFeeBps == null || exitBacktestSlFeeBps >= 0.0) { "exitBacktestSlFeeBps must be >= 0, was $exitBacktestSlFeeBps" }
    }

    companion object {
        val DEFAULT = AppConfig()
    }
}
