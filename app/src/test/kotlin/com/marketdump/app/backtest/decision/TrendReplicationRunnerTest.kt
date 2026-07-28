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
 * Gate B2 (`--mode=trend-replication`) synthetic end-to-end + every fail-closed guard.
 *
 * World: a deterministic rising tape spanning BOTH registered cohorts — the REAL July prior bounds
 * (registration constants) and a fresh post-park window anchored 1h after the prior seal. Prices
 * rise linearly, so parity slopes recompute exactly and both variants resolve LONG everywhere;
 * with the arm ≡ always-trade on such a tape, the deterministic first-failing clause is the paired
 * LB vs always (all-zero deltas ⇒ LB = 0), which pins the FAIL-branch semantics without needing a
 * hand-crafted PASS world.
 */
class TrendReplicationRunnerTest {

    private val hourMs = 3_600_000L
    private val minMs = 60_000L

    private val priorFrom = TrendReplicationRunner.REGISTERED_PRIOR_FROM_MS
    private val priorThrough = TrendReplicationRunner.REGISTERED_PRIOR_THROUGH_MS
    private val parkAt = priorThrough + 1 * hourMs
    private val freshStart = parkAt + 1 * hourMs

    /** Linear rising price: +0.05/h (4h-candle Δ=0.2 ⇒ slope ≈ 0.11–0.14%/candle at p≈145–175 — above the 0.05 floor). */
    private fun priceAt(tMs: Long): Double = 100.0 + (tMs - (priorFrom - 40L * 24 * hourMs)) / hourMs.toDouble() * 0.05

    private fun candle(startMs: Long, interval: String, symbol: String): MarketEvent.CandleUpdate {
        val o = priceAt(startMs)
        val c = priceAt(startMs + 1)
        return MarketEvent.CandleUpdate(
            id = "c_${symbol}_${interval}_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = symbol,
            interval = interval,
            open = o, high = o + 0.2, low = o - 0.2, close = c,
            volume = 1.0,
            confirmed = true,
        )
    }

    private fun series(interval: String, stepMs: Long, fromMs: Long, toMs: Long, symbol: String): List<MarketEvent.CandleUpdate> {
        val start = (fromMs / stepMs) * stepMs
        return generateSequence(start) { it + stepMs }.takeWhile { it <= toMs }.map { candle(it, interval, symbol) }.toList()
    }

    private val worldFrom = priorFrom - 40L * 24 * hourMs
    private val worldTo = freshStart + (TrendReplicationRunner.REGISTERED_FRESH_CYCLES * 2L + 60) * hourMs

    private val provider = object : KlineProvider {
        override suspend fun getKlines(
            symbol: String,
            interval: String,
            limit: Int,
            category: String,
            startTimeMs: Long?,
            endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            val stepMs = when (interval) {
                "240" -> 240 * minMs
                "D" -> 24 * hourMs
                "60" -> 60 * minMs
                "5" -> 5 * minMs
                else -> return emptyList()
            }
            return series(interval, stepMs, startTimeMs ?: worldFrom, minOf(endTimeMs ?: worldTo, worldTo), symbol)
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

    private fun persistedSlopeAt(symbol: String, asOfMs: Long): Double {
        val c4h = series("240", 240 * minMs, worldFrom, asOfMs + 240 * minMs, symbol)
        return TrendDirectionRule.slopePercent(
            TrendDirectionRule.usableCandles(c4h, TrendDirectionRule.FOUR_HOUR_INTERVAL_MS, asOfMs),
            TrendDirectionRule.SLOPE_WINDOW,
        )!!
    }

    private fun darkRow(cycle: String, symbol: String, atMs: Long) = ReplayDirectionEvaluation(
        id = "ev-$cycle-$symbol",
        cycleId = cycle,
        symbol = symbol,
        evaluatedAtMs = atMs,
        directionSource = "TREND",
        executionMode = "MARKET",
        resolvedDirection = "LONG",
        consideredDirection = null,
        score = 0.1,
        signalPrice = priceAt(atMs),
        signalPriceObservedAtMs = atMs,
        variant = "FOUR_HOUR",
        reason = null,
        evidence = mapOf("slope4hPct" to persistedSlopeAt(symbol, atMs), "slopeFloorPct" to 0.0),
        featureAsOfMs = atMs,
        dark = true,
    )

    /** [count] complete cycles (BTC at t, ETH at t+1min), 2h apart, starting at [startMs]. */
    private fun cohortRows(prefix: String, startMs: Long, count: Int): List<ReplayDirectionEvaluation> =
        (0 until count).flatMap { i ->
            val t = startMs + i * 2 * hourMs
            listOf(darkRow("$prefix-$i", "BTCUSDT", t), darkRow("$prefix-$i", "ETHUSDT", t + minMs))
        }

    private fun priorRows() = cohortRows("jul", priorFrom + 2 * hourMs, TrendReplicationRunner.REGISTERED_PRIOR_CYCLES)
    private fun freshRows() = cohortRows("aug", freshStart, TrendReplicationRunner.REGISTERED_FRESH_CYCLES)

    private fun fixture(evals: List<ReplayDirectionEvaluation>) = ReplayFixture(
        schemaVersion = 4,
        cases = emptyList(),
        directionEvaluations = evals,
        directionEvaluationsTotal = evals.size,
    )

    private fun args(
        fresh: List<ReplayDirectionEvaluation>,
        prediction: String = "loop38-b2: synthetic machinery check",
        cohortFromMs: Long? = null,
        parkActivatedAtMs: Long = parkAt,
    ): TrendReplicationRunner.Args {
        val freshDark = fresh.filter { it.dark }.sortedWith(compareBy({ it.evaluatedAtMs }, { it.cycleId }, { it.symbol }))
        return TrendReplicationRunner.Args(
            prediction = prediction,
            parkActivatedAtMs = parkActivatedAtMs,
            cohortFromMs = cohortFromMs ?: freshDark.first().evaluatedAtMs,
            cohortThroughMs = freshDark.last().evaluatedAtMs,
            priorCohortFromMs = priorFrom,
            priorCohortThroughMs = priorThrough,
            profile = profile,
            profileEcho = "**Deployment profile** (synthetic): $profile",
        )
    }

    private fun runner() = TrendReplicationRunner(ExitRuleBacktestRunner(config, provider), config)

    private fun runBlockingB2(evals: List<ReplayDirectionEvaluation>, args: TrendReplicationRunner.Args): String =
        kotlinx.coroutines.runBlocking { runner().run(fixture(evals), args) }

    @Test
    fun `end-to-end - preflight passes, economics computed, deterministic FAIL branch on the rising tape`() = runTest {
        val fresh = freshRows()
        val report = runner().run(fixture(priorRows() + fresh), args(fresh))

        assertTrue(report.contains("rows selected: ${TrendReplicationRunner.REGISTERED_FRESH_ROWS}")) { report }
        assertTrue(report.contains("rows selected: ${TrendReplicationRunner.REGISTERED_PRIOR_ROWS}")) { report }
        assertTrue(report.contains("## Population — Fresh (post-park)")) { report }
        assertTrue(report.contains("## Population — Prior (July B1, recomputed under B2 cutoff)")) { report }
        assertTrue(report.contains("max |drift| 0.00000000")) { "parity must be exactly zero:\n$report" }
        assertTrue(report.contains("| pooled | ${TrendReplicationRunner.ARM_ID} |")) { report }
        // Rising tape invariants: arm ≡ always-trade ⇒ EXACTLY-zero paired deltas (LB=0 fails the
        // >0 bar; Δ both halves 0.000/0.000), and an all-wins tape ⇒ PF=Infinity, which the
        // REGISTERED finite-PF clause correctly fails closed (suspicious perfection is never a pass).
        assertTrue(report.contains("- [ ] fresh paired LB > 0 vs always_trade_4h — 0.000")) { report }
        assertTrue(report.contains("- [ ] fresh chrono Δ vs always > 0 in BOTH halves — 0.000/0.000")) { report }
        assertTrue(report.contains("- [ ] fresh PF finite >= 1.3 — Infinity")) { report }
        assertTrue(report.contains("- [x] fresh paired LB > 0 vs flat_noaction")) { report }
        assertTrue(report.contains("## STATUS: GATE_B2_FAIL (first failing clause:")) { report }
        assertTrue(!report.contains("GATE_B2_PASS")) { report }
    }

    @Test
    fun `fresh cohort incomplete - INVALID before any economics`() = runTest {
        val fresh = freshRows().dropLast(1) // 559 rows
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh, args(freshRows())) // args from the FULL set; selection sees 559
        }
        assertTrue(ex.message!!.contains("fresh cohort incomplete")) { ex.message!! }
        assertTrue(ex.message!!.contains("559 of 560")) { ex.message!! }
    }

    @Test
    fun `supplied bounds must match the deterministic selection`() = runTest {
        val fresh = freshRows()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh, args(fresh, cohortFromMs = freshStart - 1))
        }
        assertTrue(ex.message!!.contains("do not match the deterministic selection")) { ex.message!! }
    }

    @Test
    fun `a cycle with a wrong symbol set is INVALID - partial first cycle can never be skipped`() = runTest {
        val fresh = freshRows().toMutableList()
        // Replace cycle aug-0's ETH row with an off-universe symbol: still 560 rows / 280 cycles.
        val idx = fresh.indexOfFirst { it.cycleId == "aug-0" && it.symbol == "ETHUSDT" }
        fresh[idx] = fresh[idx].copy(symbol = "LTCUSDT", id = "ev-aug-0-LTC")
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh, args(fresh))
        }
        assertTrue(ex.message!!.contains("incomplete/malformed")) { ex.message!! }
    }

    @Test
    fun `mixed population - a trading-lane row sharing a fresh key is INVALID`() = runTest {
        val fresh = freshRows()
        val committee = darkRow("aug-3", "BTCUSDT", freshStart + 3 * 2 * hourMs + 30 * minMs).copy(
            id = "cmt-aug-3",
            dark = false,
            directionSource = "COMMITTEE",
            variant = null,
            evidence = emptyMap(),
            featureAsOfMs = null,
        )
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh + committee, args(fresh))
        }
        assertTrue(ex.message!!.contains("trading-lane evaluation")) { ex.message!! }
    }

    @Test
    fun `prior cohort row-count mismatch is INVALID`() = runTest {
        val fresh = freshRows()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows().drop(2) + fresh, args(fresh))
        }
        assertTrue(ex.message!!.contains("prior cohort has 328")) { ex.message!! }
    }

    @Test
    fun `prediction without the registered loop38-b2 tag is refused`() = runTest {
        val fresh = freshRows()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh, args(fresh, prediction = "some other experiment"))
        }
        assertTrue(ex.message!!.contains("registered tag")) { ex.message!! }
    }

    @Test
    fun `park activation inside the prior window is refused`() = runTest {
        val fresh = freshRows()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            runBlockingB2(priorRows() + fresh, args(fresh, parkActivatedAtMs = priorThrough - 1))
        }
        assertTrue(ex.message!!.contains("not after the prior cohort")) { ex.message!! }
    }

    @Test
    fun `immature fresh horizon is INVALID pre-economics - no metrics escape`() = runTest {
        // World truncated: provider serves nothing beyond the LAST fresh signal + 1h ⇒ the final
        // rows cannot mature ⇒ skipCounts non-empty ⇒ the run must refuse BEFORE economics.
        val fresh = freshRows()
        val truncatedTo = fresh.maxOf { it.evaluatedAtMs } + 1 * hourMs
        val truncatedProvider = object : KlineProvider {
            override suspend fun getKlines(
                symbol: String,
                interval: String,
                limit: Int,
                category: String,
                startTimeMs: Long?,
                endTimeMs: Long?,
            ): List<MarketEvent.CandleUpdate> = provider.getKlines(
                symbol, interval, limit, category, startTimeMs, endTimeMs?.coerceAtMost(truncatedTo) ?: truncatedTo,
            )
        }
        val truncatedRunner = TrendReplicationRunner(ExitRuleBacktestRunner(config, truncatedProvider), config)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { truncatedRunner.run(fixture(priorRows() + fresh), args(fresh)) }
        }
        assertTrue(ex.message!!.contains("pre-economics")) { ex.message!! }
        assertTrue(ex.message!!.contains("immature_horizon")) { ex.message!! }
    }

    @Test
    fun `sealed CLI - duplicates and forbidden knobs are rejected`() {
        val base = arrayOf(
            "--mode=trend-replication", "--prediction=\"loop38-b2: x\"", "--profile=/p",
            "--park-activated-at=1", "--cohort-from=2", "--cohort-through=3",
            "--prior-cohort-from=4", "--prior-cohort-through=5",
        )
        validateReplicationArgs(base) // exact allowlist passes

        val dup = assertThrows(IllegalArgumentException::class.java) {
            validateReplicationArgs(base + "--cohort-from=99")
        }
        assertTrue(dup.message!!.contains("duplicate argument")) { dup.message!! }

        for (forbidden in listOf("--horizon-hours=24", "--cutoff=1", "--trend-floor=0.1", "--trend-variant=FOUR_HOUR", "--floors-sensitivity=0.2", "--seed=7")) {
            val ex = assertThrows(IllegalArgumentException::class.java) {
                validateReplicationArgs(base + forbidden)
            }
            assertTrue(ex.message!!.contains("forbidden/unknown")) { "$forbidden: ${ex.message}" }
        }
    }
}
