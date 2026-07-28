package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.strategy.TrendDirectionRule

/**
 * `--mode=trend-replication` (Gate B2, Loop 38): the TERMINAL one-shot replication of the SINGLE
 * frozen arm on the post-park fresh cohort, plus the pooled July+fresh robustness veto.
 *
 * This is a CONFIRMATORY gate on untouched data, not an amendment to Gate B1 (whose sealed FAIL
 * stays frozen). Everything result-bearing is a REGISTRATION CONSTANT in this file — arm, floor,
 * horizon, cohort sizes, prior bounds, bars — the CLI supplies only provenance identifiers that are
 * validated against the constants. Design registered in ledger §"Loop 38 — COST TEARDOWN →
 * FLAT-PARK + Gate B2 REGISTRATION"; runbook `docs/ops/loop/gate-b2-runbook.md`.
 *
 * Honesty rails beyond [TrendReplayCohort]'s shared guards:
 *  - PREFLIGHT BEFORE ECONOMICS: every population/maturity/integrity check runs and fails closed
 *    BEFORE any arm metric is computed — an INVALID attempt exposes nothing (unlike B1, which
 *    computes and then labels PROVISIONAL);
 *  - deterministic fresh selection: rows strictly after the recorded park-activation instant,
 *    ordered by (evaluatedAt, cycleId, symbol), first [REGISTERED_FRESH_ROWS] rows — no skipping,
 *    supplied bounds must equal the first/last selected rows, every cycle complete (a partial
 *    first cycle ⇒ INVALID, never silently skipped);
 *  - MIXED-POPULATION guard by (cycleId, symbol) KEY: any trading-lane evaluation, taken case, or
 *    non_action sharing a fresh key invalidates the run (the post-park window must be
 *    committee-free — the retired comparator cannot silently re-enter as 0R);
 *  - the pooled veto runs July and fresh INDEPENDENTLY from clean state (never one concatenated
 *    simulator carrying occupancy/halts across the calendar gap); pooled PF from the union of
 *    executed trades' netPnlPct; pooled bootstrap on the concatenated (disjoint) day deltas;
 *  - FLAT is an explicit all-0R baseline — never an ersatz committee.
 */
internal class TrendReplicationRunner(
    private val exit: ExitRuleBacktestRunner,
    private val config: AppConfig,
) {

    data class Args(
        val prediction: String,
        /** The verified cap-0 boot instant (epoch ms) — the registered fresh-cohort anchor. */
        val parkActivatedAtMs: Long,
        /** Fresh bounds — must EQUAL the first/last selected rows (provenance, not selection). */
        val cohortFromMs: Long,
        val cohortThroughMs: Long,
        /** Prior (July B1) bounds — must EQUAL the registered constants (provenance echo). */
        val priorCohortFromMs: Long,
        val priorCohortThroughMs: Long,
        val profile: ChronologicalReplaySimulator.ChronoProfile,
        val profileEcho: String,
    )

    private class CohortEval(
        val armPicks: List<ReplayMetrics.StrategyPick>,
        val alwaysPicks: List<ReplayMetrics.StrategyPick>,
        val flatPicks: List<ReplayMetrics.StrategyPick>,
        val armChrono: ChronologicalReplaySimulator.ChronoArmResult,
        val alwaysChrono: ChronologicalReplaySimulator.ChronoArmResult,
        val armH1: ChronologicalReplaySimulator.ChronoArmResult,
        val armH2: ChronologicalReplaySimulator.ChronoArmResult,
        val alwaysH1: ChronologicalReplaySimulator.ChronoArmResult,
        val alwaysH2: ChronologicalReplaySimulator.ChronoArmResult,
    )

    suspend fun run(fixture: ReplayFixture, args: Args): String {
        // ================= PREFLIGHT (no economics computed or rendered past any failure) =================
        require(args.prediction.contains(REGISTERED_PREDICTION_TAG)) {
            "TERMINAL RUN INVALID: --prediction must carry the registered tag '$REGISTERED_PREDICTION_TAG' " +
                "(the Loop 38 ledger registration identity) — got a different prediction identity."
        }
        require(args.priorCohortFromMs == REGISTERED_PRIOR_FROM_MS && args.priorCohortThroughMs == REGISTERED_PRIOR_THROUGH_MS) {
            "TERMINAL RUN INVALID: prior cohort bounds ${args.priorCohortFromMs}..${args.priorCohortThroughMs} do not " +
                "match the registered July constants $REGISTERED_PRIOR_FROM_MS..$REGISTERED_PRIOR_THROUGH_MS."
        }
        require(args.parkActivatedAtMs > REGISTERED_PRIOR_THROUGH_MS) {
            "TERMINAL RUN INVALID: park activation ${args.parkActivatedAtMs} is not after the prior cohort — " +
                "the fresh window must be untouched post-park data."
        }

        val allDark = fixture.directionEvaluations
            .filter { it.dark && it.directionSource == "TREND" && it.executionMode == "MARKET" }
        val afterAnchor = allDark
            .filter { it.evaluatedAtMs > args.parkActivatedAtMs }
            .sortedWith(compareBy({ it.evaluatedAtMs }, { it.cycleId }, { it.symbol }))
        require(afterAnchor.size >= REGISTERED_FRESH_ROWS) {
            "TERMINAL RUN INVALID: fresh cohort incomplete — ${afterAnchor.size} of $REGISTERED_FRESH_ROWS dark rows " +
                "accrued after park activation. No economics computed; wait for the registered N."
        }
        val fresh = afterAnchor.take(REGISTERED_FRESH_ROWS)
        require(fresh.first().evaluatedAtMs == args.cohortFromMs && fresh.last().evaluatedAtMs == args.cohortThroughMs) {
            "TERMINAL RUN INVALID: supplied fresh bounds ${args.cohortFromMs}..${args.cohortThroughMs} do not match " +
                "the deterministic selection ${fresh.first().evaluatedAtMs}..${fresh.last().evaluatedAtMs} " +
                "(first $REGISTERED_FRESH_ROWS rows after the anchor — bounds are provenance, not selection)."
        }
        val byCycle = fresh.groupBy { it.cycleId }
        require(byCycle.size == REGISTERED_FRESH_CYCLES) {
            "TERMINAL RUN INVALID: fresh selection spans ${byCycle.size} cycles, registered $REGISTERED_FRESH_CYCLES."
        }
        val badCycles = byCycle.filterValues { rows -> rows.map { it.symbol }.toSortedSet() != REGISTERED_SYMBOLS }
        require(badCycles.isEmpty()) {
            "TERMINAL RUN INVALID: ${badCycles.size} fresh cycle(s) incomplete/malformed (need exactly " +
                "$REGISTERED_SYMBOLS once each): ${badCycles.keys.take(3)} — a partial cycle is never silently skipped."
        }
        require(args.cohortFromMs > args.priorCohortThroughMs) {
            "TERMINAL RUN INVALID: fresh window overlaps the prior cohort."
        }
        // MIXED-POPULATION guard by KEY (catches a committee row landing beyond cohort-through too).
        val freshKeys = fresh.map { it.cycleId to it.symbol }.toSet()
        val mixedEvals = fixture.directionEvaluations.filter { !it.dark && (it.cycleId to it.symbol) in freshKeys }
        require(mixedEvals.isEmpty()) {
            "TERMINAL RUN INVALID: fresh population contains ${mixedEvals.size} trading-lane evaluation(s) " +
                "(${mixedEvals.take(3).map { "${it.cycleId}:${it.symbol}" }}) — the post-park window must be " +
                "committee-free; the retired comparator cannot re-enter as silent 0R."
        }
        val mixedCases = fixture.cases.filter { (it.cycleId to it.symbol) in freshKeys }
        require(mixedCases.isEmpty()) {
            "TERMINAL RUN INVALID: ${mixedCases.size} taken case(s) share fresh keys " +
                "(${mixedCases.take(3).map { "${it.cycleId}:${it.symbol}" }}) — trades inside the park window."
        }
        val mixedNonActions = fixture.nonActions.filter { it.cycleId != null && (it.cycleId to it.symbol) in freshKeys }
        require(mixedNonActions.isEmpty()) {
            "TERMINAL RUN INVALID: ${mixedNonActions.size} committee non_action(s) share fresh keys — " +
                "the post-park window must be committee-free."
        }

        val prior = allDark.filter { it.evaluatedAtMs in args.priorCohortFromMs..args.priorCohortThroughMs }
        require(prior.size == REGISTERED_PRIOR_ROWS) {
            "TERMINAL RUN INVALID: prior cohort has ${prior.size} dark rows, registered $REGISTERED_PRIOR_ROWS — " +
                "the fixture does not reproduce the sealed July population."
        }
        val priorByCycle = prior.groupBy { it.cycleId }
        require(priorByCycle.size == REGISTERED_PRIOR_CYCLES) {
            "TERMINAL RUN INVALID: prior cohort spans ${priorByCycle.size} cycles, registered $REGISTERED_PRIOR_CYCLES."
        }

        // Shared integrity (dups/committee/timing/parity/explained-cap) + forward points, per cohort,
        // each with its OWN clean simulator and its OWN maturity-correct fetch bound.
        val pathIntervalMs = (exit.intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * 60_000L
        val freshCutoff = args.cohortThroughMs + REGISTERED_HORIZON_HOURS * MS_PER_HOUR
        val priorCutoff = args.priorCohortThroughMs + REGISTERED_HORIZON_HOURS * MS_PER_HOUR
        val freshForward = ReplayForwardSimulator(exit, config, REGISTERED_HORIZON_HOURS, freshCutoff, freshCutoff + pathIntervalMs)
        val priorForward = ReplayForwardSimulator(exit, config, REGISTERED_HORIZON_HOURS, priorCutoff, priorCutoff + pathIntervalMs)
        val freshPrep = TrendReplayCohort.validateAndPrepare(fixture, fresh, exit, freshForward)
        val priorPrep = TrendReplayCohort.validateAndPrepare(fixture, prior, exit, priorForward)

        // COMPLETENESS preflight: the terminal run requires EVERY registered row scoreable — any skip
        // (immature horizon, missing path/ATR, zero stop) is an INVALID attempt, not missingness.
        require(freshPrep.skipCounts.isEmpty()) {
            "TERMINAL RUN INVALID (pre-economics): fresh cohort has non-scoreable rows ${freshPrep.skipCounts} — " +
                "if immature_horizon: the run is EARLY (need last row + ${REGISTERED_HORIZON_HOURS}h + one closed " +
                "path candle); otherwise data integrity failed. Nothing was computed."
        }
        require(priorPrep.skipCounts.isEmpty()) {
            "TERMINAL RUN INVALID (pre-economics): prior cohort has non-scoreable rows ${priorPrep.skipCounts}."
        }

        // ================= ECONOMICS (preflight fully passed) =================
        val chrono = ChronologicalReplaySimulator(args.profile)
        val freshEval = evalCohort(chrono, freshPrep)
        val priorEval = evalCohort(chrono, priorPrep)

        val vsFlatFresh = ReplayMetrics.strategyPairedDelta(ARM_ID, ARM_FLAT, freshEval.armPicks, freshEval.flatPicks)
        val vsAlwaysFresh = ReplayMetrics.strategyPairedDelta(ARM_ID, ARM_ALWAYS, freshEval.armPicks, freshEval.alwaysPicks)

        val freshClauses: List<Triple<String, Boolean, String>> = listOf(
            Triple("fresh_first_half chrono netR > 0", freshEval.armH1.netR > 0.0, freshEval.armH1.netR.fmt()),
            Triple("fresh_second_half chrono netR > 0", freshEval.armH2.netR > 0.0, freshEval.armH2.netR.fmt()),
            Triple("fresh full-window chrono netR > 0", freshEval.armChrono.netR > 0.0, freshEval.armChrono.netR.fmt()),
            Triple(
                "fresh PF finite >= $MIN_PF",
                freshEval.armChrono.pfExecuted.isFinite() && freshEval.armChrono.pfExecuted >= MIN_PF,
                freshEval.armChrono.pfExecuted.fmt(),
            ),
            Triple(
                "fresh >= $MIN_TRADES executed trades",
                freshEval.armChrono.trades.size >= MIN_TRADES,
                "${freshEval.armChrono.trades.size}",
            ),
            Triple(
                "fresh maxDD <= $ARM_ALWAYS",
                freshEval.armChrono.maxDrawdownR <= freshEval.alwaysChrono.maxDrawdownR + 1e-9,
                "${freshEval.armChrono.maxDrawdownR.fmt()} vs ${freshEval.alwaysChrono.maxDrawdownR.fmt()}",
            ),
            Triple("fresh paired LB > 0 vs $ARM_FLAT", vsFlatFresh.ciLowerBound > 0.0, vsFlatFresh.ciLowerBound.fmt()),
            Triple("fresh paired LB > 0 vs $ARM_ALWAYS", vsAlwaysFresh.ciLowerBound > 0.0, vsAlwaysFresh.ciLowerBound.fmt()),
            Triple(
                "fresh >= ${ReplayMetrics.MIN_UNIQUE_DAYS} UTC days in both contrasts",
                !vsFlatFresh.lowBlockN && !vsAlwaysFresh.lowBlockN,
                "${vsFlatFresh.uniqueUtcDays}/${vsAlwaysFresh.uniqueUtcDays}",
            ),
            Triple(
                "fresh chrono Δ vs always > 0 in BOTH halves",
                freshEval.armH1.netR - freshEval.alwaysH1.netR > 0.0 && freshEval.armH2.netR - freshEval.alwaysH2.netR > 0.0,
                "${(freshEval.armH1.netR - freshEval.alwaysH1.netR).fmt()}/${(freshEval.armH2.netR - freshEval.alwaysH2.netR).fmt()}",
            ),
        )

        // Pooled robustness veto — independent clean-state cohorts, aggregated by SUM / union / concat.
        val pooledNetR = freshEval.armChrono.netR + priorEval.armChrono.netR
        val pooledTrades = freshEval.armChrono.trades + priorEval.armChrono.trades
        val pooledGrossWin = pooledTrades.map { it.netPnlPct }.filter { it > 0.0 }.sum()
        val pooledGrossLoss = pooledTrades.map { it.netPnlPct }.filter { it <= 0.0 }.sum()
        val pooledPf = when {
            pooledGrossLoss < 0.0 -> pooledGrossWin / -pooledGrossLoss
            pooledGrossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val vsFlatPooled = ReplayMetrics.strategyPairedDelta(
            ARM_ID, ARM_FLAT, freshEval.armPicks + priorEval.armPicks, freshEval.flatPicks + priorEval.flatPicks,
        )
        val vsAlwaysPooled = ReplayMetrics.strategyPairedDelta(
            ARM_ID, ARM_ALWAYS, freshEval.armPicks + priorEval.armPicks, freshEval.alwaysPicks + priorEval.alwaysPicks,
        )
        val pooledClauses: List<Triple<String, Boolean, String>> = listOf(
            Triple("pooled (July+fresh) summed chrono netR > 0", pooledNetR > 0.0, pooledNetR.fmt()),
            Triple("pooled PF (union of executed trades) finite >= $MIN_PF", pooledPf.isFinite() && pooledPf >= MIN_PF, pooledPf.fmt()),
            Triple("pooled paired LB > 0 vs $ARM_FLAT", vsFlatPooled.ciLowerBound > 0.0, vsFlatPooled.ciLowerBound.fmt()),
            Triple("pooled paired LB > 0 vs $ARM_ALWAYS", vsAlwaysPooled.ciLowerBound > 0.0, vsAlwaysPooled.ciLowerBound.fmt()),
        )

        val allPass = (freshClauses + pooledClauses).all { it.second }
        val firstFail = (freshClauses + pooledClauses).firstOrNull { !it.second }?.first
        val status = if (allPass) {
            "GATE_B2_PASS_PENDING_GATE_A — FREEZE arm: $ARM_ID (variant=$REGISTERED_VARIANT, floor=$REGISTERED_FLOOR). " +
                "No flip: Gate A (registered bars) + operator decision remain ahead."
        } else {
            "GATE_B2_FAIL (first failing clause: $firstFail) — remain FLAT; no second look on this cohort."
        }

        // ================= REPORT =================
        val report = StringBuilder()
        report.appendLine("# Gate B2 — trend-replication (TERMINAL one-shot; schema v${fixture.schemaVersion})")
        report.appendLine()
        report.appendLine("**Prediction (pre-registered):** ${args.prediction}")
        report.appendLine()
        report.appendLine(args.profileEcho)
        report.appendLine()
        report.appendLine(
            "**Registration constants:** arm=$ARM_ID (variant=$REGISTERED_VARIANT floor=$REGISTERED_FLOOR), " +
                "horizon=${REGISTERED_HORIZON_HOURS}h, fresh=$REGISTERED_FRESH_CYCLES cycles/$REGISTERED_FRESH_ROWS rows " +
                "anchored at park-activation=${args.parkActivatedAtMs}, prior=July B1 sealed " +
                "$REGISTERED_PRIOR_FROM_MS..$REGISTERED_PRIOR_THROUGH_MS ($REGISTERED_PRIOR_ROWS rows). " +
                "Bars registered in ledger §\"Loop 38\"; B1's sealed FAIL stays frozen — this is a NEW confirmatory gate.",
        )
        report.appendLine()
        appendCohortSection(report, "Fresh (post-park)", fresh.size, freshPrep, freshForward, freshCutoff)
        appendCohortSection(report, "Prior (July B1, recomputed under B2 cutoff)", prior.size, priorPrep, priorForward, priorCutoff)
        report.appendLine("## Arms")
        report.appendLine("| cohort | arm | trades | netR(chrono) | PF(chrono) | win% | maxDD(R) | netR(p1) | suppressed |")
        report.appendLine("|---|---|---|---|---|---|---|---|---|")
        appendArmRows(report, "fresh", freshEval)
        appendArmRows(report, "prior", priorEval)
        report.appendLine(
            "| pooled | $ARM_ID | ${pooledTrades.size} | ${pooledNetR.fmt()} | ${pooledPf.fmt()} | - | " +
                "max(${priorEval.armChrono.maxDrawdownR.fmt()}, ${freshEval.armChrono.maxDrawdownR.fmt()}) " +
                "(descriptive — no pooled equity curve) | - | - |",
        )
        report.appendLine()
        report.appendLine("## Clauses (ALL must hold)")
        for ((clause, ok, value) in freshClauses + pooledClauses) {
            report.appendLine("- [${if (ok) "x" else " "}] $clause — $value")
        }
        report.appendLine()
        report.appendLine("## STATUS: $status")
        report.appendLine()
        report.appendLine(
            "> Terminal discipline: ONE result-bearing run; preflight (population/maturity/mixed-key/parity) " +
                "failed closed BEFORE any economics; cohorts simulated INDEPENDENTLY from clean state (no " +
                "cross-cohort occupancy/halt carry); pooled PF from the union of executed trades' netPnlPct; " +
                "pooled bootstrap on concatenated disjoint UTC-day deltas (seed=${ReplayMetrics.BOOTSTRAP_SEED}, " +
                "B=${ReplayMetrics.BOOTSTRAP_B}); the July −9.56R headline is historical context — the prior leg " +
                "here is RECOMPUTED under B2's cutoff and the current public-candle fingerprint.",
        )
        return report.toString()
    }

    private fun evalCohort(
        chrono: ChronologicalReplaySimulator,
        prep: TrendReplayCohort.Prepared,
    ): CohortEval {
        val rows = prep.rows
        val armDirs = HashMap<String, SignalDirection?>()
        val alwaysDirs = HashMap<String, SignalDirection?>()
        for (r in rows) {
            if (r.key in prep.explainedNoReadKeys) {
                // Live could not read features at this cycle — every arm (baselines included) is
                // forced to the live-faithful NoAction=0R (registered amendment semantics).
                armDirs[r.key] = null
                alwaysDirs[r.key] = null
                continue
            }
            armDirs[r.key] = TrendDirectionRule.evaluate(
                candles4h = prep.c4hBySymbol.getValue(r.symbol),
                candles1d = prep.c1dBySymbol.getValue(r.symbol),
                asOfMs = r.featureAsOfMs,
                variant = REGISTERED_VARIANT,
                minAbsSlopePct = REGISTERED_FLOOR,
            ).direction
            alwaysDirs[r.key] = TrendDirectionRule.evaluate(
                candles4h = prep.c4hBySymbol.getValue(r.symbol),
                candles1d = prep.c1dBySymbol.getValue(r.symbol),
                asOfMs = r.featureAsOfMs,
                variant = TrendVariant.FOUR_HOUR,
                minAbsSlopePct = 0.0,
            ).direction
        }

        fun pickFor(point: ReplayForwardSimulator.PreparedPoint, dir: SignalDirection?): ReplayMetrics.StrategyPick {
            val simmed = dir?.let { point.simFor(it) }
            return ReplayMetrics.StrategyPick(
                pointId = point.pointKey,
                symbol = point.symbol,
                utcDay = point.utcDay,
                direction = simmed?.let { dir!!.name },
                r = simmed?.horizonRealized?.rMultiple ?: 0.0,
                netPnlPct = simmed?.horizonRealized?.netPnlPct ?: 0.0,
                unresolved = simmed?.horizonRealized?.unresolved ?: false,
            )
        }

        val scoreable = prep.scoreable
        val armPicks = scoreable.map { (row, pt) -> pickFor(pt, armDirs[row.key]) }
        val alwaysPicks = scoreable.map { (row, pt) -> pickFor(pt, alwaysDirs[row.key]) }
        val flatPicks = scoreable.map { (_, pt) ->
            ReplayMetrics.StrategyPick(pt.pointKey, pt.symbol, pt.utcDay, null, 0.0, 0.0, false)
        }

        // The dark point key IS PreparedPoint.pointKey (rows are prepared under their own keys).
        val points = scoreable.values.toList()
        val armChrono = chrono.run(ARM_ID, points, { p -> armDirs[p.pointKey] }, MarketChronoEntry)
        val alwaysChrono = chrono.run(ARM_ALWAYS, points, { p -> alwaysDirs[p.pointKey] }, MarketChronoEntry)

        // Halves: Gate B1's EXACT registered rule — sorted distinct UTC days, first floor(D/2) days.
        val days = points.map { it.utcDay }.distinct().sorted()
        val h1Days = days.take(days.size / 2).toSet()
        val h1Points = points.filter { it.utcDay in h1Days }
        val h2Points = points.filter { it.utcDay !in h1Days }
        val armH1 = chrono.run(ARM_ID, h1Points, { p -> armDirs[p.pointKey] }, MarketChronoEntry)
        val armH2 = chrono.run(ARM_ID, h2Points, { p -> armDirs[p.pointKey] }, MarketChronoEntry)
        val alwaysH1 = chrono.run(ARM_ALWAYS, h1Points, { p -> alwaysDirs[p.pointKey] }, MarketChronoEntry)
        val alwaysH2 = chrono.run(ARM_ALWAYS, h2Points, { p -> alwaysDirs[p.pointKey] }, MarketChronoEntry)

        return CohortEval(
            armPicks = armPicks,
            alwaysPicks = alwaysPicks,
            flatPicks = flatPicks,
            armChrono = armChrono,
            alwaysChrono = alwaysChrono,
            armH1 = armH1,
            armH2 = armH2,
            alwaysH1 = alwaysH1,
            alwaysH2 = alwaysH2,
        )
    }

    private fun appendCohortSection(
        report: StringBuilder,
        title: String,
        selectedRows: Int,
        prep: TrendReplayCohort.Prepared,
        forward: ReplayForwardSimulator,
        cutoffMs: Long,
    ) {
        report.appendLine("## Population — $title")
        report.appendLine("- rows selected: $selectedRows; scoreable: ${prep.scoreable.size}; skipped: ${prep.skipCounts}")
        val symbols = prep.rows.map { it.symbol }.distinct().sorted()
        val trendFps = symbols.joinToString(" ") { s ->
            "$s[${ReplayForwardSimulator.fingerprintOf("4h", prep.c4hBySymbol.getValue(s))} " +
                "${ReplayForwardSimulator.fingerprintOf("1d", prep.c1dBySymbol.getValue(s))}]"
        }
        report.appendLine("- kline windows: ${forward.klineFingerprint()} | trend: $trendFps")
        report.appendLine(
            "- parity audit: ${prep.parityChecked} slope-checked, ${prep.parityConsistentNoRead} consistent no-reads, " +
                "max |drift| ${"%.8f".format(prep.maxDriftPct)} %/candle (tolerance ${TrendReplayCohort.PARITY_SLOPE_TOLERANCE_PCT}) — PASS",
        )
        report.appendLine(
            "- explained no-reads (ALL arms forced 0R; cap ${prep.explainedNoReadCap}): ${prep.explainedNoReads.size}" +
                (if (prep.explainedNoReads.isEmpty()) "" else " — ${prep.explainedNoReads}"),
        )
        report.appendLine("- economic cutoff: $cutoffMs (cohortThrough + ${REGISTERED_HORIZON_HOURS}h; fetch extends one path candle for maturity only)")
        report.appendLine()
    }

    private fun appendArmRows(report: StringBuilder, cohort: String, eval: CohortEval) {
        fun row(id: String, ch: ChronologicalReplaySimulator.ChronoArmResult?, picks: List<ReplayMetrics.StrategyPick>) {
            val p1 = ReplayMetrics.summarizeStrategy(id, picks)
            report.appendLine(
                "| $cohort | $id | ${ch?.trades?.size ?: 0} | ${ch?.netR?.fmt() ?: "-"} | ${ch?.pfExecuted?.fmt() ?: "-"} | " +
                    "${ch?.executedWinRatePct?.fmt() ?: "-"} | ${ch?.maxDrawdownR?.fmt() ?: "-"} | ${p1.netR.fmt()} | " +
                    "${ch?.suppressionCounts ?: "-"} |",
            )
        }
        row(ARM_ID, eval.armChrono, eval.armPicks)
        row(ARM_ALWAYS, eval.alwaysChrono, eval.alwaysPicks)
        row(ARM_FLAT, null, eval.flatPicks)
    }

    private fun Double.fmt(): String = "%.3f".format(this)

    companion object {
        // ---------- REGISTRATION CONSTANTS (Loop 38; changing ANY of these = a NEW registration) ----------
        /** The frozen arm: predicted winner BEFORE Gate B1, ranked first in it. Not a CLI knob. */
        val REGISTERED_VARIANT = TrendVariant.FOUR_HOUR_DAILY_AGREEMENT
        const val REGISTERED_FLOOR = 0.05
        const val REGISTERED_HORIZON_HOURS = 48
        const val REGISTERED_FRESH_ROWS = 560
        const val REGISTERED_FRESH_CYCLES = 280
        val REGISTERED_SYMBOLS = sortedSetOf("BTCUSDT", "ETHUSDT")

        /** The sealed July B1 cohort (prior leg of the pooled veto) — must match the CLI echo exactly. */
        const val REGISTERED_PRIOR_FROM_MS = 1_783_765_243_000L
        const val REGISTERED_PRIOR_THROUGH_MS = 1_784_974_843_000L
        const val REGISTERED_PRIOR_ROWS = 330
        const val REGISTERED_PRIOR_CYCLES = 165

        /** The --prediction must carry this tag — the run refuses a non-Loop-38 prediction identity. */
        const val REGISTERED_PREDICTION_TAG = "loop38-b2"

        const val ARM_ID = "daily_agreement_f0.05"
        const val ARM_ALWAYS = "always_trade_4h"
        const val ARM_FLAT = "flat_noaction"
        const val MIN_PF = 1.3
        const val MIN_TRADES = 30

        private const val MS_PER_HOUR = 3_600_000L
    }
}
