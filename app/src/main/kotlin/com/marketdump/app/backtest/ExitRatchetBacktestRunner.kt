package com.marketdump.app.backtest

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.MarketEvent
import kotlin.random.Random

/**
 * EVAL-ONLY breakeven-ratchet backtest (ADR-006 §4.x): does moving the stop to `entry ± lockR×risk` once a
 * trade reaches +`triggerR` favorable beat the STATIC frozen ATR exit (ADR-006 §4.1)?
 *
 * Reuses the production [ExitRuleBacktestRunner] verbatim (fetchRange / gridEntries / atrPlanFor / simulate /
 * perTrade / simulateBreakevenRatchet). Changes NOTHING live: no AppConfig write, no orders, no DB. The two
 * arms are paired per entry — identical entries, ATR geometry, and path — so the Δ is apples-to-apples; a
 * paired Δ-net-R block-bootstrap (resampled by UTC day, deterministic seed) gives the 95% lower bound.
 *
 * Entries are GRID-only (mechanics) — like [ExitSweepRunner] this harness reads no signal history, so it
 * ranks the ratchet's exit MECHANICS but is NOT ADR-006 §4.4 signal-conditioned eligible. The report says so.
 */
internal class ExitRatchetBacktestRunner(
    private val config: AppConfig,
    private val klineProvider: KlineProvider,
) {
    private val runner = ExitRuleBacktestRunner(config, klineProvider)

    data class ArmStats(
        val trades: Int,
        val winRatePct: Double,
        val avgNetPct: Double,
        val avgR: Double,
        val profitFactor: Double,
        val avgMaePct: Double,
        val unresolvedRatePct: Double,
    )

    /** Paired Δ(ratchet − static) over the common risk-normalizable trades, plus the help/hurt breakdown. */
    data class PairedDelta(
        val commonN: Int,
        val meanDeltaR: Double,
        val meanDeltaNetPct: Double,
        val ciLowerR: Double,   // 95% lower bound of mean Δ-net-R, block-bootstrapped by UTC day
        val improved: Int,      // ratchet net% > static — sign of the per-trade Δ only, NOT a win/loss claim
        val worsened: Int,      // ratchet net% < static
        val unchanged: Int,
    )

    private data class PairTrade(
        val entryTimeMs: Long,
        val staticR: Double?,
        val ratchetR: Double?,
        val staticNet: Double,
        val ratchetNet: Double,
    )

    suspend fun run(symbols: List<String>, nowMs: Long, triggerR: Double, lockR: Double): RatchetReport {
        val startMs = nowMs - config.exitBacktestLookbackDays.toLong() * MS_PER_DAY
        // 1-minute path: the live ratchet worker would poll ~every 60s, so activation must be evaluated on
        // 1-min closes — coarser candles miss a +triggerR close that retraces before the next close. Both arms
        // walk the SAME 1-min path so the paired Δ stays apples-to-apples.
        val pathInterval = "1"
        val pathIntervalMs = MS_PER_MINUTE
        val interval = config.exitAtrInterval
        // Reuse the runner's interval→minutes conversion so D/W codes get correct warmup (a raw toLong would
        // fall back to 1 min and under-warm the ATR, dropping early entries).
        val intervalMs = (runner.intervalToMinutes(interval)?.toLong() ?: 1L) * MS_PER_MINUTE
        val warmupMs = config.exitAtrPeriod.toLong() * WARMUP_MULT * intervalMs

        val degraded = ArrayList<String>()
        val staticTrades = ArrayList<ExitRuleBacktestRunner.RealizedTrade>()
        val ratchetTrades = ArrayList<ExitRuleBacktestRunner.RealizedTrade>()
        val pairs = ArrayList<PairTrade>()
        val exitCounts = HashMap<ExitRuleBacktestRunner.RatchetExit, Int>()
        val staticExitCounts = HashMap<ExitRuleBacktestRunner.RatchetExit, Int>()
        // Track the WORST-covered symbol's first path candle (latest start). If a young listing or the page
        // cap leaves a symbol with less history than requested, the report shows ACTUAL coverage honestly.
        var worstCoverStartMs = Long.MIN_VALUE

        for (symbol in symbols) {
            val fetched = runCatching {
                val path = runner.fetchRange(symbol, pathInterval, startMs, nowMs)
                val atrCandles = runner.fetchRange(symbol, interval, startMs - warmupMs, nowMs)
                path to atrCandles
            }.getOrElse { degraded += symbol; null } ?: continue
            val (path, atrCandles) = fetched
            // A successful-but-EMPTY read is incomplete coverage, not a clean zero — flag it degraded rather
            // than silently computing stats from the other symbols only.
            if (path.isEmpty()) { degraded += symbol; continue }
            // No usable ATR history (need > period candles to form an ATR and any entry) → flag the symbol,
            // don't let it sit "covered" while silently contributing zero trades.
            if (atrCandles.size <= config.exitAtrPeriod) { degraded += symbol; continue }
            worstCoverStartMs = maxOf(worstCoverStartMs, path.first().timestamp.toEpochMilliseconds())
            // Drop entries whose decision lands in the warmup region (entryTimeMs < startMs).
            val entries = runner.gridEntries(atrCandles, config).filter { it.entryTimeMs >= startMs }
            for (entry in entries) {
                if (entry.atrIndex !in atrCandles.indices) continue
                val fillIdx = path.indexOfFirst { it.timestamp.toEpochMilliseconds() >= entry.entryTimeMs }
                if (fillIdx < 0) continue
                // Fill-gap guard: skip an entry whose nearest path candle is more than one PATH bar (1 min)
                // after the intended entry — a data hole or page-cap truncation, where using it would fabricate
                // a delayed fill at a price never contemporaneous with the decision (corrupting the paired stats).
                if (path[fillIdx].timestamp.toEpochMilliseconds() > entry.entryTimeMs + pathIntervalMs) continue
                val entryPrice = path[fillIdx].open
                if (entryPrice <= 0.0) continue
                val preEntry = atrCandles.subList(0, entry.atrIndex + 1)
                val plan = runner.atrPlanFor(entry.direction, entryPrice, preEntry) ?: continue
                val subPath = path.subList(fillIdx, path.size)
                // Static arm uses the SAME SL-first pessimistic tie-break the ratchet arm uses internally;
                // categorize its exit too so the report can show the full-stop-frequency reduction directly.
                val staticTouch = runner.simulate(entry.direction, entryPrice, plan, subPath)
                val staticCat = when (staticTouch) {
                    is ExitRuleBacktestRunner.Touch.Tp -> ExitRuleBacktestRunner.RatchetExit.TAKE_PROFIT
                    is ExitRuleBacktestRunner.Touch.Sl, is ExitRuleBacktestRunner.Touch.Both -> ExitRuleBacktestRunner.RatchetExit.ORIGINAL_STOP
                    is ExitRuleBacktestRunner.Touch.Unresolved -> ExitRuleBacktestRunner.RatchetExit.UNRESOLVED
                }
                staticExitCounts[staticCat] = (staticExitCounts[staticCat] ?: 0) + 1
                val staticRt = runner.perTrade(entry.direction, entryPrice, plan, staticTouch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
                val ratchet = runner.simulateBreakevenRatchet(entry.direction, entryPrice, plan, subPath, triggerR, lockR)
                exitCounts[ratchet.exit] = (exitCounts[ratchet.exit] ?: 0) + 1
                staticTrades += staticRt
                ratchetTrades += ratchet.realized
                pairs += PairTrade(entry.entryTimeMs, staticRt.rMultiple, ratchet.realized.rMultiple, staticRt.netPnlPct, ratchet.realized.netPnlPct)
            }
        }

        val coveredDays = if (worstCoverStartMs == Long.MIN_VALUE) 0 else ((nowMs - worstCoverStartMs) / MS_PER_DAY).toInt()
        // Truncation = the worst-covered symbol's path starts more than one path bar after the requested start
        // (young listing or page-cap limit). Direct timestamp compare — not day-floored — so we never hide ~24h.
        val truncated = worstCoverStartMs != Long.MIN_VALUE && worstCoverStartMs > startMs + pathIntervalMs
        return RatchetReport(
            symbols = symbols,
            windowDays = config.exitBacktestLookbackDays,
            coveredDays = coveredDays,
            truncated = truncated,
            triggerR = triggerR,
            lockR = lockR,
            atrGeometry = "${interval}/${config.exitAtrPeriod}/${config.exitAtrStopMultiplier}/${config.exitRewardRiskRatio}",
            staticArm = summarize(staticTrades),
            ratchetArm = summarize(ratchetTrades),
            paired = pairedDelta(pairs),
            ratchetExitCounts = exitCounts,
            staticExitCounts = staticExitCounts,
            degraded = degraded,
            bootstrapSeed = BOOTSTRAP_SEED,
            bootstrapB = BOOTSTRAP_B,
        )
    }

    private fun summarize(trades: List<ExitRuleBacktestRunner.RealizedTrade>): ArmStats {
        val net = trades.map { it.netPnlPct }
        val wins = net.filter { it > 0.0 }
        val losses = net.filter { it <= 0.0 }
        val rmuls = trades.mapNotNull { it.rMultiple }
        val maes = trades.map { it.maePct }
        val grossWin = wins.sum()
        val grossLoss = losses.sum() // <= 0
        val pf = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val resolved = wins.size + losses.size
        return ArmStats(
            trades = trades.size,
            winRatePct = if (resolved > 0) wins.size.toDouble() / resolved * 100.0 else 0.0,
            avgNetPct = if (net.isNotEmpty()) net.average() else 0.0,
            avgR = if (rmuls.isNotEmpty()) rmuls.average() else 0.0,
            profitFactor = pf,
            avgMaePct = if (maes.isNotEmpty()) maes.average() else 0.0,
            unresolvedRatePct = if (trades.isNotEmpty()) trades.count { it.unresolved }.toDouble() / trades.size * 100.0 else 0.0,
        )
    }

    private fun pairedDelta(pairs: List<PairTrade>): PairedDelta {
        val eps = 1e-6
        var improved = 0
        var worsened = 0
        var unchanged = 0
        for (p in pairs) {
            val d = p.ratchetNet - p.staticNet
            when {
                d > eps -> improved++
                d < -eps -> worsened++
                else -> unchanged++
            }
        }
        // Common = both arms risk-normalizable (rMultiple != null). Static and ratchet share the original
        // risk so this is essentially "riskPct > 0"; the filter keeps the paired set well-defined.
        val common = pairs.filter { it.staticR != null && it.ratchetR != null }
        if (common.isEmpty()) return PairedDelta(0, 0.0, 0.0, 0.0, improved, worsened, unchanged)
        val meanDeltaR = common.map { it.ratchetR!! - it.staticR!! }.average()
        val meanDeltaNet = common.map { it.ratchetNet - it.staticNet }.average()
        // Resample by UTC day to respect intra-day autocorrelation; deterministic via a fixed seed.
        val byDay: Map<Long, List<Double>> = common.groupBy({ it.entryTimeMs / MS_PER_DAY }, { it.ratchetR!! - it.staticR!! })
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
        return PairedDelta(common.size, meanDeltaR, meanDeltaNet, lower, improved, worsened, unchanged)
    }

    data class RatchetReport(
        val symbols: List<String>,
        val windowDays: Int,
        val coveredDays: Int,
        val truncated: Boolean,
        val triggerR: Double,
        val lockR: Double,
        val atrGeometry: String,
        val staticArm: ArmStats,
        val ratchetArm: ArmStats,
        val paired: PairedDelta,
        val ratchetExitCounts: Map<ExitRuleBacktestRunner.RatchetExit, Int>,
        val staticExitCounts: Map<ExitRuleBacktestRunner.RatchetExit, Int>,
        val degraded: List<String>,
        val bootstrapSeed: Long,
        val bootstrapB: Int,
    ) {
        fun render(): String = buildString {
            appendLine("=== breakeven-ratchet exit backtest (EVAL-ONLY) ===")
            appendLine("*** MECHANICS-ONLY: grid entries — NOT ADR-006 §4.4-eligible. Re-run signal-conditioned before any proposal. ***")
            appendLine("symbols=$symbols  window=${windowDays}d  atrGeometry=$atrGeometry  triggerR=${fmt(triggerR)}  lockR=${fmt(lockR)}")
            if (truncated) {
                appendLine("*** COVERAGE: worst-covered symbol's 1-min path reached only ~${coveredDays}d of the requested ${windowDays}d (young listing or page cap) — earlier entries were skipped (no fabricated fills). ***")
            }
            appendLine("paired Δ block-bootstrap: by-UTC-day, seed=$bootstrapSeed, B=$bootstrapB, CI=95% lower bound")
            if (degraded.isNotEmpty()) appendLine("DEGRADED (excluded — fetch failed or insufficient history): $degraded")
            appendLine()
            appendLine(ROW.format("arm", "N", "win%", "avgNet%", "avgR", "PF", "MAE%", "unres%"))
            appendLine("-".repeat(72))
            appendLine(armRow("static", staticArm))
            appendLine(armRow("ratchet", ratchetArm))
            appendLine()
            appendLine("paired Δ (ratchet − static) over ${paired.commonN} common trades:")
            appendLine("  Δ avg-net% = ${fmt(paired.meanDeltaNetPct)}   Δ avg-R = ${fmt(paired.meanDeltaR)}   Δ-net-R 95% CI lower = ${fmt(paired.ciLowerR)}")
            appendLine("  per-trade Δ vs static (sign of net Δ — not a win/loss claim): improved=${paired.improved}  worsened=${paired.worsened}  unchanged=${paired.unchanged}")
            appendLine("  static  exits: " + ExitRuleBacktestRunner.RatchetExit.entries.joinToString("  ") { "${it.name.lowercase()}=${staticExitCounts[it] ?: 0}" })
            appendLine("  ratchet exits: " + ExitRuleBacktestRunner.RatchetExit.entries.joinToString("  ") { "${it.name.lowercase()}=${ratchetExitCounts[it] ?: 0}" })
            appendLine()
            // §4.4 bar: paired Δ positive AND beats static AND clears the SAME absolute floors the live ENABLE
            // gate enforces (avg-R and profit-factor) — "less bad than static" must never read as a pass.
            val minAvgR = ExitRuleBacktestRunner.BacktestReport.MIN_AVG_R
            val minPf = ExitRuleBacktestRunner.BacktestReport.MIN_PROFIT_FACTOR
            val clears = paired.ciLowerR > 0.0 &&
                ratchetArm.avgR > staticArm.avgR &&
                ratchetArm.avgR > minAvgR &&
                ratchetArm.profitFactor >= minPf
            val verdict = if (clears) {
                "ratchet clears the STATISTICAL bar on this GRID sample — Δ-net-R 95% lower bound > 0, beats static avg-R, AND meets the absolute floors (avg-R > ${fmt(minAvgR)} & PF >= ${fmt(minPf)}). NOTE: grid-only — full ADR-006 §4.4 still needs signal-conditioned entries + the spec window; re-run signal-conditioned before any proposal."
            } else {
                "ratchet does NOT clear the statistical bar (needs ALL of: Δ-net-R 95% lower bound > 0, avg-R > static, avg-R > ${fmt(minAvgR)}, PF >= ${fmt(minPf)}). [grid-only — not full §4.4 regardless.]"
            }
            appendLine("READ: $verdict")
            appendLine("CAVEATS: (1) grid entries ⇒ mechanics-only, NOT signal-conditioned (re-run before any live proposal).")
            appendLine("         (2) NO live exit change is implied (ADR-006 §4.1). A flip needs the full §4.4 gate + human confirm.")
        }

        private fun armRow(name: String, s: ArmStats) = ROW.format(
            name, s.trades.toString(), fmt(s.winRatePct), fmt(s.avgNetPct), fmt(s.avgR), pf(s.profitFactor),
            fmt(s.avgMaePct), fmt(s.unresolvedRatePct),
        )
        private fun fmt(v: Double) = if (v.isFinite()) String.format("%.3f", v) else "inf"
        private fun pf(v: Double) = if (v.isInfinite()) "inf" else String.format("%.3f", v)

        private companion object {
            const val ROW = "%-9s %5s %7s %8s %7s %7s %7s %7s"
        }
    }

    private companion object {
        const val MS_PER_MINUTE = 60_000L
        const val MS_PER_DAY = 86_400_000L
        const val WARMUP_MULT = 5L
        const val BOOTSTRAP_B = 1000
        const val BOOTSTRAP_SEED = 42L
        const val CI_LOWER_PCTL = 0.025
    }
}
