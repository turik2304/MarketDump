package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.strategy.TrendDirectionRule
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * Synthetic end-to-end for `--mode=trend-sweep`: a deterministic kline world (rising 4h + daily trend,
 * flat hourly ATR, rising 5m path) + a hand-built v4 fixture. Exercises population validation, the
 * live==replay parity audit (evidence slopes are computed from the SAME candles the runner refetches),
 * committee-lane missingness accounting, both scoring passes, and the PROVISIONAL maturity banner.
 */
class TrendSweepRunnerTest {

    private companion object {
        /** Harvested from the pre-extraction run — the byte-exact Gate B1 synthetic report. */
        const val B1_CHARACTERIZATION_SHA256 = "c01eb2364a40fd2e92753b4497e0b7377e70aef683d8e721cd1687d56852c7df"
    }

    private val hourMs = 3_600_000L

    private fun candle(startMs: Long, interval: String, open: Double, high: Double, low: Double, close: Double) =
        MarketEvent.CandleUpdate(
            id = "c_${interval}_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = "BTCUSDT",
            interval = interval,
            open = open, high = high, low = low, close = close,
            volume = 1.0,
            confirmed = true,
        )

    /** Rising 4h series: close 100 + 0.1/candle over 0..480h. */
    private val c4h = (0..120).map { k ->
        val close = 100.0 + k * 0.1
        candle(k * 4 * hourMs, "240", close - 0.05, close + 0.2, close - 0.2, close)
    }

    /** Rising daily series: close 100 + 1.0/candle over 0..500h. */
    private val c1d = (0..20).map { k ->
        val close = 100.0 + k * 1.0
        candle(k * 24 * hourMs, "D", close - 0.5, close + 0.6, close - 0.6, close)
    }

    /** Flat hourly ATR series over 390..455h: range 99..101 around close 100 ⇒ ATR = 2 (2%). */
    private val cAtr = (390..455).map { h ->
        candle(h * hourMs, "60", 100.0, 101.0, 99.0, 100.0)
    }

    /** Rising 5m path over 396..460h: 100 → ~106 (early LONG TPs hit; later entries may stay unresolved). */
    private val cPath = (0 until (64 * 12)).map { i ->
        val startMs = 396 * hourMs + i * 5 * 60_000L
        val base = 100.0 + i * (6.0 / (64 * 12))
        candle(startMs, "5", base, base + 0.15, base - 0.15, base + 0.05)
    }

    private val provider = object : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            val series = when (interval) {
                "240" -> c4h
                "D" -> c1d
                "60" -> cAtr
                "5" -> cPath
                else -> emptyList()
            }
            return series
                .filter { c ->
                    (startTimeMs == null || c.timestamp.toEpochMilliseconds() >= startTimeMs) &&
                        (endTimeMs == null || c.timestamp.toEpochMilliseconds() <= endTimeMs)
                }
                .takeLast(limit)
        }
    }

    private val config = AppConfig.DEFAULT.copy(
        exitAtrEnabled = true,
        exitAtrInterval = "60",
        exitBacktestPathInterval = "5",
        exitAtrPeriod = 2,
        exitAtrStopMultiplier = 1.0,
        exitRewardRiskRatio = 2.0,
        exitMinStopPercent = 0.0001,
        exitMaxStopPercent = 100.0,
        exitBacktestFeeBps = 5.5,
        exitBacktestSlippageBps = 2.0,
    )

    private val profile = ChronologicalReplaySimulator.ChronoProfile(
        cycleMinutes = 120,
        cooldownMinutes = 60,
        antiWhipsawEnabled = true,
        antiWhipsawStopCountThreshold = 3,
        antiWhipsawLookbackCycles = 4,
        antiWhipsawCooldownCycles = 2,
        maxDailyLossPercent = 3.0,
        maxWeeklyLossPercent = 7.0,
        maxRiskPerTradePercent = 1.0,
        reversalShadowMode = true,
    )

    /** Evidence slope computed from the SAME 4h series the runner refetches ⇒ parity drift is exactly 0. */
    private fun persistedSlopeAt(asOfMs: Long): Double =
        TrendDirectionRule.slopePercent(
            TrendDirectionRule.usableCandles(c4h, TrendDirectionRule.FOUR_HOUR_INTERVAL_MS, asOfMs),
            TrendDirectionRule.SLOPE_WINDOW,
        )!!

    private fun darkRow(cycle: String, atMs: Long) = ReplayDirectionEvaluation(
        id = "ev-$cycle",
        cycleId = cycle,
        symbol = "BTCUSDT",
        evaluatedAtMs = atMs,
        directionSource = "TREND",
        executionMode = "MARKET",
        resolvedDirection = "LONG",
        consideredDirection = null,
        score = 0.1,
        signalPrice = 100.0,
        signalPriceObservedAtMs = atMs,
        variant = "FOUR_HOUR",
        reason = null,
        evidence = mapOf("slope4hPct" to persistedSlopeAt(atMs), "slopeFloorPct" to 0.0),
        featureAsOfMs = atMs,
        dark = true,
    )

    private fun committeeRow(cycle: String, atMs: Long, direction: String?) = ReplayDirectionEvaluation(
        id = "cmt-$cycle",
        cycleId = cycle,
        symbol = "BTCUSDT",
        evaluatedAtMs = atMs,
        directionSource = "COMMITTEE",
        executionMode = "MARKET",
        resolvedDirection = direction,
        consideredDirection = null,
        score = 0.6,
        signalPrice = 100.0,
        signalPriceObservedAtMs = null,
        variant = null,
        reason = if (direction == null) "Consensus 33% below minimum 67%" else null,
        evidence = emptyMap(),
        featureAsOfMs = null,
        dark = false,
    )

    private fun fixture(evals: List<ReplayDirectionEvaluation>) = ReplayFixture(
        schemaVersion = 4,
        cases = emptyList(),
        directionEvaluations = evals,
        directionEvaluationsTotal = evals.size,
    )

    private fun args(cohortThrough: Long, cutoff: Long) = TrendSweepRunner.Args(
        prediction = "synthetic machinery check",
        horizonHours = 48,
        cohortFromMs = 0L,
        cohortThroughMs = cohortThrough,
        cutoffMs = cutoff,
        sensitivityFloors = emptyList(),
        profile = profile,
        profileEcho = "**Deployment profile** (synthetic): $profile",
    )

    @Test
    fun `end-to-end synthetic sweep - population, parity PASS, committee missingness, provisional maturity`() = runTest {
        // Signals at 400/412/424/436h. Cutoff 460h ⇒ 436h+48h=484h immature → PROVISIONAL banner.
        val evals = listOf(
            darkRow("cyc1", 400 * hourMs),
            darkRow("cyc2", 412 * hourMs),
            darkRow("cyc3", 424 * hourMs),
            darkRow("cyc4", 436 * hourMs),
            committeeRow("cyc1", 400 * hourMs + 60_000L, "LONG"),
            committeeRow("cyc2", 412 * hourMs + 60_000L, null), // observed abstain
            // cyc3/cyc4: committee rows MISSING (gate-suppressed cycles) → counted, scored 0R.
        )
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val report = runner.run(fixture(evals), args(cohortThrough = 448 * hourMs, cutoff = 460 * hourMs))

        assertTrue(report.contains("dark TREND rows: 4 total; 4 in cohort window")) { report }
        assertTrue(report.contains("PROVISIONAL")) { report }
        assertTrue(report.contains("GATE_B_PROVISIONAL")) { report }
        assertTrue(report.contains("max |drift| 0.00000000")) { "parity must be exactly zero:\n$report" }
        assertTrue(report.contains("missing rows 2")) { report }
        assertTrue(report.contains("| always_trade_4h |")) { report }
        assertTrue(report.contains("| committee_observed |")) { report }
        assertTrue(report.contains("| daily_agreement_f0.05 |")) { report }
        assertTrue(report.contains("## H1 selection")) { report }
        // Rising trend at ~0.07%/candle: the 0.1 floor vetoes everything → that arm trades 0.
        assertTrue(report.contains("| four_hour_f0.1 | 0 |")) { report }
        assertTrue(report.contains("kline windows:")) { report }
    }

    @Test
    fun `characterization - synthetic end-to-end report is byte-stable (Gate B1 extraction guard)`() = runTest {
        // Pins the ENTIRE report byte-for-byte. The TrendReplayCohort extraction (Loop 38) must
        // not change ONE byte of Gate B1 output — if this fails, print the report and diff.
        val evals = listOf(
            darkRow("cyc1", 400 * hourMs),
            darkRow("cyc2", 412 * hourMs),
            darkRow("cyc3", 424 * hourMs),
            darkRow("cyc4", 436 * hourMs),
            committeeRow("cyc1", 400 * hourMs + 60_000L, "LONG"),
            committeeRow("cyc2", 412 * hourMs + 60_000L, null),
        )
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val report = runner.run(fixture(evals), args(cohortThrough = 448 * hourMs, cutoff = 460 * hourMs))
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(report.toByteArray()).joinToString("") { "%02x".format(it) }
        assertTrue(digest == B1_CHARACTERIZATION_SHA256) {
            "Gate B1 report drifted (sha256 $digest != $B1_CHARACTERIZATION_SHA256):\n$report"
        }
    }

    @Test
    fun `duplicate dark keys fail a primary run closed`() = runTest {
        val evals = listOf(darkRow("cyc1", 400 * hourMs), darkRow("cyc1", 401 * hourMs).copy(id = "ev-dup"))
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { runner.run(fixture(evals), args(448 * hourMs, 460 * hourMs)) }
        }
        assertTrue(ex.message!!.contains("duplicate dark keys"))
    }

    @Test
    fun `a corrupted persisted slope fails the parity audit closed`() = runTest {
        val bad = darkRow("cyc1", 400 * hourMs).let {
            it.copy(evidence = it.evidence + ("slope4hPct" to -5.0)) // wrong SIGN and magnitude
        }
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { runner.run(fixture(listOf(bad)), args(448 * hourMs, 460 * hourMs)) }
        }
        assertTrue(ex.message!!.contains("parity violated")) { ex.message!! }
    }

    /** The 07-19 prod shape: live journaled NO direction, NO slope, an explicit reason. */
    private fun explainedNoReadRow(cycle: String, atMs: Long) = darkRow(cycle, atMs).copy(
        resolvedDirection = null,
        reason = "insufficient_kline_history",
        evidence = mapOf("slopeFloorPct" to 0.0), // live never computed a slope
    )

    @Test
    fun `an explained no-read stays in the population, forces all arms to 0R, and is reported`() = runTest {
        val evals = listOf(
            darkRow("cyc1", 400 * hourMs),
            explainedNoReadRow("cyc2", 412 * hourMs),
            darkRow("cyc3", 424 * hourMs),
            darkRow("cyc4", 436 * hourMs),
            committeeRow("cyc1", 400 * hourMs + 60_000L, "LONG"),
            committeeRow("cyc2", 412 * hourMs + 60_000L, null),
        )
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val report = runner.run(fixture(evals), args(cohortThrough = 448 * hourMs, cutoff = 460 * hourMs))

        assertTrue(report.contains("dark TREND rows: 4 total; 4 in cohort window")) { report }
        assertTrue(
            report.contains("explained no-reads") &&
                report.contains("cyc2:BTCUSDT: reason='insufficient_kline_history' (replay would resolve LONG)"),
        ) { report }
        // The audit still PASSes and the slope-checked count excludes the no-read row (3, not 4).
        assertTrue(report.contains("3 slope-checked")) { report }
        assertTrue(report.contains("— PASS")) { report }
    }

    @Test
    fun `an unexplained null-direction no-read still fails the parity audit closed`() = runTest {
        val unexplained = explainedNoReadRow("cyc1", 400 * hourMs).copy(reason = null)
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { runner.run(fixture(listOf(unexplained)), args(448 * hourMs, 460 * hourMs)) }
        }
        assertTrue(ex.message!!.contains("FULL-RULE-DIRECTION-MISMATCH persisted=null")) { ex.message!! }
    }

    @Test
    fun `explained no-reads above the registered cap fail closed`() = runTest {
        // 2 explained of 4 rows > cap max(1, floor(4 * 0.01)) = 1 — systemic degradation must not hide.
        val evals = listOf(
            darkRow("cyc1", 400 * hourMs),
            explainedNoReadRow("cyc2", 412 * hourMs),
            explainedNoReadRow("cyc3", 424 * hourMs),
            darkRow("cyc4", 436 * hourMs),
        )
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { runner.run(fixture(evals), args(448 * hourMs, 460 * hourMs)) }
        }
        assertTrue(ex.message!!.contains("explained no-read row(s) exceed the registered cap")) { ex.message!! }
    }

    @Test
    fun `schema below v4 is refused`() = runTest {
        val runner = TrendSweepRunner(ExitRuleBacktestRunner(config, provider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                runner.run(fixture(listOf(darkRow("cyc1", 400 * hourMs))).copy(schemaVersion = 3), args(448 * hourMs, 460 * hourMs))
            }
        }
        assertTrue(ex.message!!.contains("schema v4"))
    }
}
