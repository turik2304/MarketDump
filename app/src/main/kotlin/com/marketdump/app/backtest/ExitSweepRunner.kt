package com.marketdump.app.backtest

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.MarketEvent
import com.marketdump.strategy.AtrEstimator
import com.marketdump.strategy.AtrExitPlanner
import kotlin.random.Random

/**
 * ADR-006 §4.6 — EVAL-ONLY ATR exit-parameter sweep / proposal harness.
 *
 * Scores a 600-candidate grid of exit configs against the incumbent over PUBLIC Bybit klines, reusing
 * the production [ExitRuleBacktestRunner] simulator verbatim (fetchRange / gridEntries / atrPlanFor /
 * simulate / perTrade). Changes NOTHING live: no AppConfig write, no orders, no DB. Lookahead-free —
 * RMA warmup is fetched BEFORE the window and entries are filtered to `entryTimeMs >= startMs`.
 *
 * Entries are GRID-only (mechanics): this harness does not read signal history, so it can rank exit
 * GEOMETRY but can never satisfy the full ADR-006 §4.4 gate (which requires signal-conditioned entries).
 * The report says so loudly and `signalConditioned` is always false.
 *
 * Correctness — ENTRY INVARIANCE: entry sets depend only on (interval, period). The paired Δ-net-R
 * block-bootstrap is therefore computed ONLY within the incumbent's (interval, period) cell, where
 * candidates share the entry set; across cells the comparison is unpaired (ranking + floors only).
 */
internal class ExitSweepRunner(
    private val baseConfig: AppConfig,
    private val klineProvider: KlineProvider,
) {
    // Reused only for its (config-independent) fetch + pure helpers; candidate geometry is injected.
    private val runner = ExitRuleBacktestRunner(baseConfig, klineProvider)

    data class CandidateKey(
        val interval: String,
        val period: Int,
        val stopMult: Double,
        val rr: Double,
        val estimator: AtrEstimator,
    )

    data class CandidateStats(
        val trades: Int,        // covered entries (a plan was produced)
        val entryN: Int,        // entries with a valid fill the candidate could attempt to plan (coverage denom)
        val winRatePct: Double,
        val avgWinPct: Double,
        val avgLossPct: Double,
        val profitFactor: Double,
        val expectancyPct: Double,
        val avgR: Double,
        val avgMaePct: Double,
        val unresolvedRatePct: Double,
        val oosAvgR: Double?,   // expanding walk-forward: mean per-test-fold avg-R (low-trade folds suppressed)
    ) {
        /** Fraction of plannable entries the candidate actually covered (1.0 = no planning gaps). */
        val entryCoverage: Double get() = if (entryN > 0) trades.toDouble() / entryN else 0.0
    }

    /** Paired Δ(candidate − incumbent) net-R block-bootstrap CI (resampled by UTC day). */
    data class BootstrapCi(
        val lowerBound: Double,
        val meanDelta: Double,
        val commonN: Int,
        val coverage: Double,
        val lowCoverage: Boolean,
    )

    data class Proposal(
        val key: CandidateKey,
        val stats: CandidateStats,
        val sameCellAsIncumbent: Boolean,
        val beatsIncumbent: Boolean,
        val clearsFloor: Boolean,
        val ci: BootstrapCi?,    // non-null only for same-cell, non-incumbent candidates
        /** Geometry gate (NOT the full §4.4 gate — that also requires signal-conditioned entries). */
        val geometryPass: Boolean,
    )

    private data class SweepTrade(val entryId: String, val entryTimeMs: Long, val trade: ExitRuleBacktestRunner.RealizedTrade)
    private data class CandidateResult(val key: CandidateKey, val stats: CandidateStats, val trades: List<SweepTrade>)

    suspend fun run(symbols: List<String>, nowMs: Long): SweepReport {
        val startMs = nowMs - baseConfig.exitBacktestLookbackDays.toLong() * MS_PER_DAY
        val pathInterval = baseConfig.exitBacktestPathInterval
        val maxPeriod = PERIODS.max()

        // --- single fetch per (symbol, interval); ATR candles get warmup BEFORE the window for RMA seeding ---
        val degraded = ArrayList<String>()
        val atrBySymbolInterval = LinkedHashMap<String, Map<String, List<MarketEvent.CandleUpdate>>>()
        val pathBySymbol = LinkedHashMap<String, List<MarketEvent.CandleUpdate>>()
        for (symbol in symbols) {
            runCatching {
                val path = runner.fetchRange(symbol, pathInterval, startMs, nowMs)
                val perInterval = LinkedHashMap<String, List<MarketEvent.CandleUpdate>>()
                for (interval in INTERVALS) {
                    val intervalMs = (interval.toLongOrNull() ?: 1L) * MS_PER_MINUTE
                    val warmupMs = maxPeriod.toLong() * WARMUP_MULT * intervalMs
                    perInterval[interval] = runner.fetchRange(symbol, interval, startMs - warmupMs, nowMs)
                }
                path to perInterval
            }.fold(
                onSuccess = { (path, perInterval) ->
                    pathBySymbol[symbol] = path
                    atrBySymbolInterval[symbol] = perInterval
                },
                onFailure = { degraded += symbol },
            )
        }

        val incumbentKey = CandidateKey(
            baseConfig.exitAtrInterval, baseConfig.exitAtrPeriod,
            baseConfig.exitAtrStopMultiplier, baseConfig.exitRewardRiskRatio, AtrEstimator.SMA,
        )

        // --- evaluate the full grid; entries are generated once per (interval, period) cell ---
        val results = ArrayList<CandidateResult>()
        for (interval in INTERVALS) {
            for (period in PERIODS) {
                // Cell entries (shared across this cell's mult × rr × estimator): use the CELL's config,
                // and drop any entry whose decision lands in the warmup region (entryTimeMs < startMs).
                val cellEntryConfig = baseConfig.copy(exitAtrInterval = interval, exitAtrPeriod = period)
                val entriesBySymbol: Map<String, List<ExitRuleBacktestRunner.EntryPoint>> =
                    pathBySymbol.keys.associateWith { symbol ->
                        val atrCandles = atrBySymbolInterval[symbol]?.get(interval).orEmpty()
                        runner.gridEntries(atrCandles, cellEntryConfig).filter { it.entryTimeMs >= startMs }
                    }
                for (mult in STOP_MULTS) {
                    for (rr in RRS) {
                        for (estimator in ESTIMATORS) {
                            val cfg = baseConfig.copy(
                                exitAtrInterval = interval, exitAtrPeriod = period,
                                exitAtrStopMultiplier = mult, exitRewardRiskRatio = rr,
                            )
                            val planner = AtrExitPlanner(cfg, estimator)
                            val trades = ArrayList<SweepTrade>()
                            var entryN = 0
                            for (symbol in pathBySymbol.keys) {
                                val atrCandles = atrBySymbolInterval[symbol]?.get(interval).orEmpty()
                                val path = pathBySymbol[symbol].orEmpty()
                                for (entry in entriesBySymbol[symbol].orEmpty()) {
                                    if (entry.atrIndex !in atrCandles.indices) continue
                                    val fillIdx = path.indexOfFirst { it.timestamp.toEpochMilliseconds() >= entry.entryTimeMs }
                                    if (fillIdx < 0) continue
                                    val entryPrice = path[fillIdx].open
                                    if (entryPrice <= 0.0) continue
                                    entryN++ // a plannable entry (valid fill) → coverage denominator
                                    val preEntry = atrCandles.subList(0, entry.atrIndex + 1)
                                    // Uncovered entries (ATR unavailable for THIS candidate) are NOT silently dropped:
                                    // entryN > trades.size lowers entryCoverage, which the gate + report surface.
                                    val plan = runner.atrPlanFor(entry.direction, entryPrice, preEntry, cfg, planner) ?: continue
                                    val touch = runner.simulate(entry.direction, entryPrice, plan, path.subList(fillIdx, path.size))
                                    val rt = runner.perTrade(entry.direction, entryPrice, plan, touch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
                                    trades += SweepTrade("$symbol|${entry.entryTimeMs}|${entry.direction}", entry.entryTimeMs, rt)
                                }
                            }
                            results += CandidateResult(CandidateKey(interval, period, mult, rr, estimator), summarize(trades, entryN), trades)
                        }
                    }
                }
            }
        }

        val incumbent = results.firstOrNull { it.key == incumbentKey }
        val incumbentByEntry = incumbent?.trades?.associateBy { it.entryId }.orEmpty()
        val incumbentN = incumbent?.stats?.trades ?: 0

        val proposals = results
            .filter { it.key != incumbentKey }
            .map { r ->
                val sameCell = r.key.interval == incumbentKey.interval && r.key.period == incumbentKey.period
                val beats = incumbent != null && r.stats.avgR > incumbent.stats.avgR
                val floor = r.stats.avgR > ExitRuleBacktestRunner.BacktestReport.MIN_AVG_R &&
                    r.stats.profitFactor >= ExitRuleBacktestRunner.BacktestReport.MIN_PROFIT_FACTOR
                val ci = if (sameCell && incumbent != null) pairedDeltaCi(r.trades, incumbentByEntry, incumbentN) else null
                Proposal(
                    key = r.key,
                    stats = r.stats,
                    sameCellAsIncumbent = sameCell,
                    beatsIncumbent = beats,
                    clearsFloor = floor,
                    ci = ci,
                    // Coverage guard: a candidate can't clear the floor on a favorable subset of entries.
                    geometryPass = floor && beats && ci != null && !ci.lowCoverage && ci.lowerBound > 0.0 &&
                        r.stats.entryCoverage >= MIN_COVERAGE,
                )
            }
            .sortedByDescending { it.stats.avgR }

        return SweepReport(
            symbols = symbols,
            windowDays = baseConfig.exitBacktestLookbackDays,
            warmupMult = WARMUP_MULT.toInt(),
            pathInterval = pathInterval,
            candidateCount = results.size,
            bootstrapSeed = BOOTSTRAP_SEED,
            bootstrapB = BOOTSTRAP_B,
            incumbent = incumbentKey,
            incumbentStats = incumbent?.stats,
            proposals = proposals,
            degraded = degraded,
            signalConditioned = false, // grid-only — never §4.4-eligible
        )
    }

    private fun summarize(trades: List<SweepTrade>, entryN: Int): CandidateStats {
        val net = trades.map { it.trade.netPnlPct }
        val winPnls = net.filter { it > 0.0 }
        val lossPnls = net.filter { it <= 0.0 }
        val rmuls = trades.mapNotNull { it.trade.rMultiple }
        val maes = trades.map { it.trade.maePct }
        val unresolved = trades.count { it.trade.unresolved }
        val grossWin = winPnls.sum()
        val grossLoss = lossPnls.sum() // <= 0
        val pf = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val resolved = winPnls.size + lossPnls.size
        return CandidateStats(
            trades = trades.size,
            entryN = entryN,
            winRatePct = if (resolved > 0) winPnls.size.toDouble() / resolved * 100.0 else 0.0,
            avgWinPct = if (winPnls.isNotEmpty()) winPnls.average() else 0.0,
            avgLossPct = if (lossPnls.isNotEmpty()) lossPnls.average() else 0.0,
            profitFactor = pf,
            expectancyPct = if (resolved > 0) (grossWin + grossLoss) / resolved else 0.0,
            avgR = if (rmuls.isNotEmpty()) rmuls.average() else 0.0,
            avgMaePct = if (maes.isNotEmpty()) maes.average() else 0.0,
            unresolvedRatePct = if (trades.isNotEmpty()) unresolved.toDouble() / trades.size * 100.0 else 0.0,
            oosAvgR = walkForwardOosAvgR(trades),
        )
    }

    /**
     * Expanding walk-forward OOS: split trades time-ordered into [WALK_FORWARD_FOLDS] folds; for each fold
     * k >= 1 the prefix [0..k) is "train" and fold k is the next-unseen test. Reports the mean of per-test-fold
     * avg-R, SUPPRESSING folds with fewer than [MIN_FOLD_TRADES] risk-normalizable trades — so a candidate
     * can't look stable off a single lucky tail fold. Null when no test fold qualifies. No shuffled folds.
     */
    private fun walkForwardOosAvgR(trades: List<SweepTrade>): Double? {
        val sorted = trades.sortedBy { it.entryTimeMs }
        val foldSize = sorted.size / WALK_FORWARD_FOLDS
        if (foldSize < 1) return null
        val foldAvgRs = ArrayList<Double>()
        for (k in 1 until WALK_FORWARD_FOLDS) {
            val testStart = k * foldSize
            val testEnd = if (k == WALK_FORWARD_FOLDS - 1) sorted.size else (k + 1) * foldSize
            val rs = sorted.subList(testStart, testEnd).mapNotNull { it.trade.rMultiple }
            if (rs.size >= MIN_FOLD_TRADES) foldAvgRs += rs.average()
        }
        return if (foldAvgRs.isNotEmpty()) foldAvgRs.average() else null
    }

    private fun pairedDeltaCi(
        candidateTrades: List<SweepTrade>,
        incumbentByEntry: Map<String, SweepTrade>,
        incumbentN: Int,
    ): BootstrapCi {
        // Common entries where BOTH have a risk-normalizable trade (rMultiple != null).
        val common: List<Pair<Long, Double>> = candidateTrades.mapNotNull { ct ->
            val inc = incumbentByEntry[ct.entryId] ?: return@mapNotNull null
            val cR = ct.trade.rMultiple ?: return@mapNotNull null
            val iR = inc.trade.rMultiple ?: return@mapNotNull null
            ct.entryTimeMs to (cR - iR)
        }
        val coverage = common.size.toDouble() / incumbentN.coerceAtLeast(1)
        if (common.isEmpty()) return BootstrapCi(0.0, 0.0, 0, coverage, lowCoverage = true)
        val meanDelta = common.map { it.second }.average()
        // Resample by UTC day to respect intra-day autocorrelation; deterministic via a fixed seed.
        val byDay: Map<Long, List<Double>> = common.groupBy({ it.first / MS_PER_DAY }, { it.second })
        val days = byDay.keys.sorted()
        val rng = Random(BOOTSTRAP_SEED)
        val means = DoubleArray(BOOTSTRAP_B) {
            var sum = 0.0
            var cnt = 0
            repeat(days.size) {
                val d = days[rng.nextInt(days.size)]
                for (v in byDay.getValue(d)) { sum += v; cnt++ }
            }
            if (cnt > 0) sum / cnt else 0.0
        }
        means.sort()
        val lower = means[(CI_LOWER_PCTL * BOOTSTRAP_B).toInt().coerceIn(0, BOOTSTRAP_B - 1)]
        return BootstrapCi(lower, meanDelta, common.size, coverage, lowCoverage = coverage < MIN_COVERAGE)
    }

    data class SweepReport(
        val symbols: List<String>,
        val windowDays: Int,
        val warmupMult: Int,
        val pathInterval: String,
        val candidateCount: Int,
        val bootstrapSeed: Long,
        val bootstrapB: Int,
        val incumbent: CandidateKey,
        val incumbentStats: CandidateStats?,
        val proposals: List<Proposal>,
        val degraded: List<String>,
        val signalConditioned: Boolean,
    ) {
        /** Full ADR-006 §4.4 eligibility requires signal-conditioned entries — impossible for the grid harness. */
        val fullGate: Boolean get() = signalConditioned

        fun render(): String = buildString {
            appendLine("=== ATR exit sweep / proposal (ADR-006 §4.6, EVAL-ONLY) ===")
            appendLine("*** MECHANICS-ONLY: grid entries — NOT ADR-006 §4.4-eligible. Re-run signal-conditioned before any proposal. ***")
            appendLine("symbols=$symbols  window=${windowDays}d  warmup=${warmupMult}×maxPeriod  path=$pathInterval")
            appendLine("candidates=$candidateCount  bootstrap: by-UTC-day, seed=$bootstrapSeed, B=$bootstrapB, CI=95% lower bound")
            if (degraded.isNotEmpty()) appendLine("DEGRADED (fetch failed, excluded): $degraded")
            appendLine()
            appendLine("incumbent: ${keyStr(incumbent)}")
            appendLine("  ${if (incumbentStats != null) statStr(incumbentStats) else "n/a (incumbent cell produced no trades)"}")
            appendLine()

            // §4.7 headline: Wilder-RMA vs SMA at the incumbent geometry.
            val rmaTwin = proposals.firstOrNull {
                it.key == incumbent.copy(estimator = AtrEstimator.WILDER_RMA)
            }
            appendLine("RMA-vs-SMA at incumbent geometry (${incumbent.interval}/${incumbent.period}/${incumbent.stopMult}/${incumbent.rr}):")
            appendLine("  SMA  avg-R ${fmt(incumbentStats?.avgR ?: 0.0)}  (incumbent)")
            appendLine(if (rmaTwin != null) "  RMA  avg-R ${fmt(rmaTwin.stats.avgR)}  Δ=${fmt(rmaTwin.stats.avgR - (incumbentStats?.avgR ?: 0.0))}  ${ciStr(rmaTwin.ci)}" else "  RMA  n/a")
            appendLine()

            appendLine("top ${TOP_K} candidates by avg-R:")
            appendLine(ROW.format("interval/period/mult/rr/est", "N", "cov", "avgR", "PF", "expect%", "MAE%", "oosR", "Δ-CI(low)", "gate"))
            appendLine("-".repeat(118))
            for (p in proposals.take(TOP_K)) {
                appendLine(ROW.format(
                    keyStr(p.key), p.stats.trades.toString(),
                    pct(p.stats.entryCoverage),
                    fmt(p.stats.avgR), pf(p.stats.profitFactor), fmt(p.stats.expectancyPct),
                    fmt(p.stats.avgMaePct), p.stats.oosAvgR?.let { fmt(it) } ?: "n/a",
                    ciLowStr(p), if (p.geometryPass) "PASS" else "—",
                ))
            }
            appendLine()
            val passes = proposals.count { it.geometryPass }
            appendLine("geometry-PASS candidates: $passes / ${proposals.size}   fullGate (§4.4): $fullGate (grid-only)")
            appendLine("CAVEATS: (1) $candidateCount candidates ⇒ multiple-comparison false positives — PROPOSAL-ONLY, not an apply signal.")
            appendLine("         (2) at the current sample the paired CI is unlikely to clear 0 — value now is mechanics + the RMA-vs-SMA read.")
            appendLine("         (3) NO live exit change is implied (ADR-006 §4.1). A flip requires the full §4.4 signal-conditioned gate + human confirm.")
        }

        private fun keyStr(k: CandidateKey) = "${k.interval}/${k.period}/${k.stopMult}/${k.rr}/${k.estimator.name.lowercase()}"
        private fun statStr(s: CandidateStats) =
            "N=${s.trades}/${s.entryN} cov=${pct(s.entryCoverage)} win%=${fmt(s.winRatePct)} avgWin%=${fmt(s.avgWinPct)} avgLoss%=${fmt(s.avgLossPct)} " +
                "PF=${pf(s.profitFactor)} expect%=${fmt(s.expectancyPct)} avgR=${fmt(s.avgR)} MAE%=${fmt(s.avgMaePct)} unres%=${fmt(s.unresolvedRatePct)}"
        private fun ciStr(ci: BootstrapCi?) =
            if (ci == null) "" else "Δmean=${fmt(ci.meanDelta)} CIlow=${fmt(ci.lowerBound)} cov=${pct(ci.coverage)}${if (ci.lowCoverage) " LOW-COV" else ""}"
        private fun ciLowStr(p: Proposal) = when {
            !p.sameCellAsIncumbent -> "n/a(cell)"
            p.ci == null -> "n/a"
            p.ci.lowCoverage -> "low-cov"
            else -> fmt(p.ci.lowerBound)
        }
        private fun fmt(v: Double) = if (v.isFinite()) String.format("%.3f", v) else "inf"
        private fun pf(v: Double) = if (v.isInfinite()) "inf" else String.format("%.3f", v)
        private fun pct(v: Double) = String.format("%.0f%%", v * 100.0)

        private companion object {
            const val TOP_K = 20
            const val ROW = "%-30s %4s %5s %7s %7s %8s %7s %7s %10s %5s"
        }
    }

    private companion object {
        val INTERVALS = listOf("5", "60", "240")
        val PERIODS = listOf(10, 14, 21, 28)
        val STOP_MULTS = listOf(1.0, 1.25, 1.5, 1.75, 2.0)
        val RRS = listOf(1.2, 1.4, 1.6, 1.8, 2.0)
        val ESTIMATORS = AtrEstimator.entries // SMA, WILDER_RMA
        const val WARMUP_MULT = 5L
        const val MS_PER_MINUTE = 60_000L
        const val MS_PER_DAY = 86_400_000L // local — ExitRuleBacktestRunner's is private (P2)
        const val BOOTSTRAP_B = 1000
        const val BOOTSTRAP_SEED = 42L
        const val CI_LOWER_PCTL = 0.025
        const val MIN_COVERAGE = 0.95
        const val WALK_FORWARD_FOLDS = 4
        const val MIN_FOLD_TRADES = 3
    }
}
