package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.strategy.TrendDirectionRule

/**
 * `--mode=trend-sweep` (Gate B tooling): sweeps trend variant × |slope|-floor arms over the GATE-FREE
 * dark-lane population (`direction_evaluations`, `dark=true`, TREND) and scores them two ways —
 * pass 1 independent per-point (candidate-set discipline: shared scoreable set, NoAction/veto = 0R,
 * paired UTC-day block-bootstrap deltas) and pass 2 through the [ChronologicalReplaySimulator]
 * (the deployable answer). Emits a FREEZE recommendation against the pre-registered bar with status
 * `GATE_B_PASS_PENDING_GATE_A` — Gate B never flips anything.
 *
 * Honesty rails (all enforced here, all reported):
 *  - features are RECOMPUTED from public klines through the ONE shared [TrendDirectionRule]; the
 *    persisted `slope4hPct` is only a PARITY AUDIT — any direction mismatch or |drift| >
 *    [PARITY_SLOPE_TOLERANCE_PCT] INVALIDATES a primary run (fail closed, never substitute);
 *  - `COMMITTEE_OBSERVED` simulates from the committee row's OWN `evaluated_at`/prices (post-provider
 *    timing — NO inheritance of the dark row's pre-gate stamp); a missing/unscoreable committee row
 *    scores 0R and is counted as missingness, never dropped; `resolvedDirection` is intent, `reason`
 *    is diagnostic (live gates are not re-replayed);
 *  - duplicate dark keys / conflicting committee duplicates fail a primary run closed;
 *  - EXPLAINED no-reads (null direction + null slope + a journal `reason`, e.g.
 *    `insufficient_kline_history` — a live infra gap logged at live time) stay in the population
 *    with EVERY arm forced to NoAction=0R at that point (live-faithful: a live trend engine would
 *    have hit the same gap), are reported, and are capped fail-closed at
 *    [EXPLAINED_NO_READ_CAP_FRACTION] of the cohort; a null-direction row WITHOUT a reason (or any
 *    directional/slope-bearing divergence) still fails closed (registered amendment 2026-07-27,
 *    ledger §"Gate-B instrument amendment" — pre-result, verdict-neutral on the sealed cohort);
 *  - `FOUR_HOUR floor=0` IS the always-trade baseline (aliased out of candidate ranking);
 *  - halves are select-on-H1 / confirm-on-H2 with NO half-sample bootstrap LBs (MIN_UNIQUE_DAYS).
 */
internal class TrendSweepRunner(
    private val exit: ExitRuleBacktestRunner,
    private val config: AppConfig,
) {

    data class Args(
        val prediction: String,
        val horizonHours: Int,
        val cohortFromMs: Long,
        val cohortThroughMs: Long,
        val cutoffMs: Long,
        /** Extra floors beyond the PINNED primary grid — always labeled `_SENS`, never ranked. */
        val sensitivityFloors: List<Double>,
        val profile: ChronologicalReplaySimulator.ChronoProfile,
        val profileEcho: String,
    )

    private data class DarkRow(
        val key: String,
        val symbol: String,
        val evaluatedAtMs: Long,
        val featureAsOfMs: Long,
        val persistedSlope4h: Double?,
        /** The journal's ACTUAL persisted direction — the parity audit compares against THIS, not a slope-sign proxy. */
        val persistedDirection: SignalDirection?,
        /** The row's OWN persisted variant/floor — parity re-runs the FULL rule under them. */
        val persistedVariant: TrendVariant?,
        val persistedFloor: Double?,
        /** The journal reason string — what makes a no-read EXPLAINED (vs fail-closed corruption). */
        val reason: String?,
    )

    private data class ArmDef(val id: String, val variant: TrendVariant, val floor: Double, val sensitivity: Boolean)

    suspend fun run(fixture: ReplayFixture, args: Args): String {
        val report = StringBuilder()
        report.appendLine("# Gate B — trend-sweep (schema v${fixture.schemaVersion})")
        report.appendLine()
        report.appendLine("**Prediction (pre-registered):** ${args.prediction}")
        report.appendLine()
        report.appendLine(args.profileEcho)
        report.appendLine()

        // ---------- population ----------
        require(fixture.schemaVersion >= 4) { "--mode=trend-sweep requires a schema v4 fixture (direction_evaluations)" }
        val allEvals = fixture.directionEvaluations
        require(allEvals.isNotEmpty()) { "fixture has no direction_evaluations — re-export after the v2 dark deploy" }

        val darkAll = allEvals.filter { it.dark && it.directionSource == "TREND" }
        val darkInWindow = darkAll.filter { it.evaluatedAtMs in args.cohortFromMs..args.cohortThroughMs }
        val outOfWindow = darkAll.size - darkInWindow.size

        val dupKeys = darkInWindow.groupBy { "${it.cycleId}:${it.symbol}" }.filterValues { it.size > 1 }.keys
        require(dupKeys.isEmpty()) {
            "PRIMARY RUN INVALID: duplicate dark keys ${dupKeys.take(5)} (${dupKeys.size} total) — journal corruption, fail closed."
        }
        val committeeByKey = allEvals
            .filter { !it.dark && it.directionSource == "COMMITTEE" }
            .groupBy { "${it.cycleId}:${it.symbol}" }
        // ANY duplicate committee key fails closed — even same-direction duplicates differ in
        // timestamps/prices, and an arbitrary firstOrNull pick would quietly shape the baseline the
        // candidate is judged against (Codex round-3 P0).
        val committeeDupes = committeeByKey.filterValues { it.size > 1 }
        require(committeeDupes.isEmpty()) {
            "PRIMARY RUN INVALID: duplicate committee rows for keys ${committeeDupes.keys.take(5)} " +
                "(${committeeDupes.size} total) — fail closed."
        }
        // An unparseable OR non-tradable committee direction is corruption, never a silent 0R
        // abstention (weakening the COMMITTEE_OBSERVED baseline makes the candidate easier to
        // approve). The directional-resolution contract permits LONG/SHORT only — NEUTRAL parses
        // via valueOf but cannot be simulated and must fail closed (Codex round-4 P0).
        val badCommitteeDirs = committeeByKey.values.flatten().filter { row ->
            row.resolvedDirection != null &&
                runCatching { SignalDirection.valueOf(row.resolvedDirection!!) }.getOrNull()
                    .let { it != SignalDirection.LONG && it != SignalDirection.SHORT }
        }
        require(badCommitteeDirs.isEmpty()) {
            "PRIMARY RUN INVALID: unparseable/non-tradable committee resolved_direction on " +
                "${badCommitteeDirs.take(3).map { "${it.cycleId}:${it.symbol}='${it.resolvedDirection}'" }} — fail closed."
        }

        // Timing-stamp validation (fail-closed primary): a dark TREND row ALWAYS carries its own
        // feature cutoff; a null featureAsOf is journal corruption (never silently rewritten to the
        // signal time — an invented cutoff), and a cutoff AFTER the signal would be lookahead.
        val badTiming = darkInWindow.filter { it.featureAsOfMs == null || it.featureAsOfMs > it.evaluatedAtMs }
        require(badTiming.isEmpty()) {
            "PRIMARY RUN INVALID: ${badTiming.size} dark row(s) with null or post-signal feature_as_of " +
                "(${badTiming.take(3).map { "${it.cycleId}:${it.symbol}" }}) — journal corruption, fail closed."
        }
        val rows = darkInWindow.map { e ->
            DarkRow(
                key = "${e.cycleId}:${e.symbol}",
                symbol = e.symbol,
                evaluatedAtMs = e.evaluatedAtMs,
                featureAsOfMs = e.featureAsOfMs!!,
                persistedSlope4h = e.evidence["slope4hPct"],
                persistedDirection = e.resolvedDirection?.let { d ->
                    val parsed = runCatching { SignalDirection.valueOf(d) }.getOrNull()
                    require(parsed == SignalDirection.LONG || parsed == SignalDirection.SHORT) {
                        "PRIMARY RUN INVALID: dark row ${e.cycleId}:${e.symbol} carries unparseable/non-tradable resolved_direction '$d'"
                    }
                    parsed
                },
                persistedVariant = e.variant?.let { v ->
                    runCatching { TrendVariant.valueOf(v) }.getOrNull()
                        ?: error("PRIMARY RUN INVALID: dark row ${e.cycleId}:${e.symbol} carries unparseable variant '$v'")
                },
                persistedFloor = e.evidence["slopeFloorPct"],
                reason = e.reason,
            )
        }.sortedBy { it.evaluatedAtMs }
        require(rows.isNotEmpty()) { "no dark TREND rows inside the cohort window — nothing to sweep" }

        // ---------- klines: recompute features + forward outcomes ----------
        val symbols = rows.map { it.symbol }.distinct().sorted()
        val forward = ReplayForwardSimulator(exit, config, args.horizonHours, args.cutoffMs)
        val c4hBySymbol = HashMap<String, List<com.marketdump.core.model.MarketEvent.CandleUpdate>>()
        val c1dBySymbol = HashMap<String, List<com.marketdump.core.model.MarketEvent.CandleUpdate>>()
        for (symbol in symbols) {
            val symRows = rows.filter { it.symbol == symbol }
            val minAsOf = symRows.minOf { it.featureAsOfMs }
            val maxAsOf = symRows.maxOf { it.featureAsOfMs }
            val lookbackCandles = (TrendDirectionRule.SLOPE_WINDOW + KLINE_SLACK).toLong()
            c4hBySymbol[symbol] = exit.fetchRange(
                symbol, "240", minAsOf - lookbackCandles * TrendDirectionRule.FOUR_HOUR_INTERVAL_MS, maxAsOf,
            )
            c1dBySymbol[symbol] = exit.fetchRange(
                symbol, "D", minAsOf - lookbackCandles * TrendDirectionRule.DAILY_INTERVAL_MS, maxAsOf,
            )
            val cmtTimes = symRows.mapNotNull { r -> committeeByKey[r.key]?.firstOrNull()?.evaluatedAtMs }
            val earliest = minOf(symRows.minOf { it.evaluatedAtMs }, cmtTimes.minOrNull() ?: Long.MAX_VALUE)
            val latest = maxOf(symRows.maxOf { it.evaluatedAtMs }, cmtTimes.maxOrNull() ?: Long.MIN_VALUE)
            forward.prepareSymbol(symbol, earliest, latest)
        }

        // ---------- parity audit (fail-closed, EVERY row) ----------
        // The FULL-RULE replay runs for every row — null-direction rows included: a journal no-read
        // that the replay resolves directionally under the row's OWN variant/floor is a live/replay
        // DIVERGENCE, never benign missingness (Codex round-4 P0). Slope drift is additionally
        // checked whenever both slopes exist; a consistent both-null no-read is the only benign case.
        // REGISTERED AMENDMENT (2026-07-27, ledger §"Gate-B instrument amendment", pre-result): a
        // no-read the live lane EXPLAINED at live time (null direction + null slope + a journal
        // `reason`, telemetry-correlated infra gap — not rule divergence) no longer fails the run:
        // the point stays in the population, EVERY arm is forced to NoAction=0R there (the
        // live-faithful counterfactual — a live trend engine would have hit the same gap), the
        // count is reported, and > EXPLAINED_NO_READ_CAP_FRACTION of the cohort fails closed so a
        // systemically degraded feed can never hide behind per-row explanations. An UNexplained
        // no-read (no reason) and every directional/slope-bearing divergence still fail closed.
        var parityChecked = 0
        var parityConsistentNoRead = 0
        var maxDriftPct = 0.0
        val parityFailures = ArrayList<String>()
        val explainedNoReadKeys = HashSet<String>()
        val explainedNoReads = ArrayList<String>()
        for (r in rows) {
            val rowVariant = r.persistedVariant
            val rowFloor = r.persistedFloor
            if (rowVariant == null || rowFloor == null) {
                // The live source stamps variant + slopeFloorPct on EVERY dark row — absence is corruption.
                parityFailures += "${r.key}: missing variant/floor evidence — unverifiable (fail closed)"
                continue
            }
            val replayed = TrendDirectionRule.evaluate(
                candles4h = c4hBySymbol.getValue(r.symbol),
                candles1d = c1dBySymbol.getValue(r.symbol),
                asOfMs = r.featureAsOfMs,
                variant = rowVariant,
                minAbsSlopePct = rowFloor,
            )
            if (r.persistedDirection == null && r.persistedSlope4h == null && !r.reason.isNullOrBlank()) {
                explainedNoReadKeys += r.key
                explainedNoReads += "${r.key}: reason='${r.reason}' (replay would resolve ${replayed.direction})"
                continue
            }
            if (replayed.direction != r.persistedDirection) {
                parityFailures += "${r.key}: FULL-RULE-DIRECTION-MISMATCH persisted=${r.persistedDirection} " +
                    "replayed=${replayed.direction} (variant=$rowVariant, floor=$rowFloor)"
                continue
            }
            val usable = TrendDirectionRule.usableCandles(
                c4hBySymbol.getValue(r.symbol), TrendDirectionRule.FOUR_HOUR_INTERVAL_MS, r.featureAsOfMs,
            )
            val recomputed = TrendDirectionRule.slopePercent(usable, TrendDirectionRule.SLOPE_WINDOW)
            val persisted = r.persistedSlope4h
            when {
                persisted != null && recomputed != null -> {
                    parityChecked++
                    val drift = kotlin.math.abs(recomputed - persisted)
                    if (drift > maxDriftPct) maxDriftPct = drift
                    val slopeSignMismatch =
                        TrendDirectionRule.directionOf(recomputed) != TrendDirectionRule.directionOf(persisted)
                    if (slopeSignMismatch || drift > PARITY_SLOPE_TOLERANCE_PCT) {
                        parityFailures += "${r.key}: persisted=${"%.6f".format(persisted)} " +
                            "recomputed=${"%.6f".format(recomputed)}" +
                            (if (slopeSignMismatch) " SLOPE-SIGN-MISMATCH" else "")
                    }
                }
                persisted == null && recomputed == null -> parityConsistentNoRead++
                // Asymmetric slope evidence fails CLOSED even when the full-rule direction agrees
                // (Codex round-5 P0): a directional row without its persisted slope is unverifiable
                // corruption, and asymmetric slopes also shift lower-floor counterfactual arms.
                else -> parityFailures += "${r.key}: ASYMMETRIC-SLOPE-EVIDENCE " +
                    "(persisted=${persisted != null}, recomputable=${recomputed != null}, " +
                    "direction=${r.persistedDirection})"
            }
        }
        require(parityFailures.isEmpty()) {
            "PRIMARY RUN INVALID — live==replay parity violated on ${parityFailures.size} row(s) " +
                "(slope tolerance $PARITY_SLOPE_TOLERANCE_PCT %/candle): ${parityFailures.take(3)} — fail closed."
        }
        val explainedNoReadCap = maxOf(1, kotlin.math.floor(rows.size * EXPLAINED_NO_READ_CAP_FRACTION).toInt())
        require(explainedNoReads.size <= explainedNoReadCap) {
            "PRIMARY RUN INVALID — ${explainedNoReads.size} explained no-read row(s) exceed the registered cap " +
                "$explainedNoReadCap (${EXPLAINED_NO_READ_CAP_FRACTION * 100}% of ${rows.size} rows, min 1): systemic " +
                "live-feed degradation cannot hide behind per-row explanations — fail closed. ${explainedNoReads.take(3)}"
        }

        // ---------- prepared points (dark lane + committee lane at ITS OWN timing) ----------
        val prepared = rows.associateWith { forward.preparePoint(it.key, it.symbol, it.evaluatedAtMs) }
        val scoreable = prepared.filterValues { it.scoreable }
        val skipCounts = prepared.values.filter { !it.scoreable }.groupingBy { it.skippedReason ?: "?" }.eachCount()

        data class CommitteeObs(val direction: SignalDirection?, val point: ReplayForwardSimulator.PreparedPoint?)
        var committeeMissing = 0
        var committeeUnscoreable = 0
        val committeeObs = HashMap<String, CommitteeObs>()
        for (r in rows) {
            val cmt = committeeByKey[r.key]?.firstOrNull()
            if (cmt == null) {
                committeeMissing++
                committeeObs[r.key] = CommitteeObs(null, null)
                continue
            }
            // Direction parse is validated fail-closed upstream; null here = a REAL observed abstain.
            val dir = cmt.resolvedDirection?.let { SignalDirection.valueOf(it) }
            if (dir == null) {
                committeeObs[r.key] = CommitteeObs(null, null) // observed abstain — a real 0R comparator value
                continue
            }
            val pt = forward.preparePoint("${r.key}#cmt", r.symbol, cmt.evaluatedAtMs)
            if (!pt.scoreable) {
                committeeUnscoreable++
                committeeObs[r.key] = CommitteeObs(dir, null)
            } else {
                committeeObs[r.key] = CommitteeObs(dir, pt)
            }
        }

        // ---------- arms ----------
        // The PRIMARY grid is PINNED to the Loop-37-registered floors — CLI input can only ADD
        // sensitivity arms (never ranked, `_SENS`-labeled); it can never alter the result-bearing
        // search space (Codex review P0).
        val arms = buildList {
            add(ArmDef(ARM_ALWAYS, TrendVariant.FOUR_HOUR, 0.0, sensitivity = false))
            for (f in PRIMARY_FLOORS.filter { it > 0.0 }) add(ArmDef("four_hour_f$f", TrendVariant.FOUR_HOUR, f, false))
            for (f in PRIMARY_FLOORS) add(ArmDef("daily_agreement_f$f", TrendVariant.FOUR_HOUR_DAILY_AGREEMENT, f, false))
            for (f in args.sensitivityFloors.filter { it !in PRIMARY_FLOORS }) {
                if (f > 0.0) add(ArmDef("four_hour_f${f}_SENS", TrendVariant.FOUR_HOUR, f, true))
                add(ArmDef("daily_agreement_f${f}_SENS", TrendVariant.FOUR_HOUR_DAILY_AGREEMENT, f, true))
            }
        }

        // Arm directions per dark row via the ONE shared rule (recompute; veto/no-read = null = 0R).
        val armDirection = HashMap<String, Map<String, SignalDirection?>>() // armId -> key -> dir
        for (arm in arms) {
            val dirs = HashMap<String, SignalDirection?>()
            for (r in rows) {
                if (r.key in explainedNoReadKeys) {
                    // Live could not read features at this cycle (explained no-read) — EVERY arm,
                    // baselines included, is forced to the live-faithful NoAction=0R (never the
                    // replay's full-history direction: that would be knowledge live didn't have).
                    dirs[r.key] = null
                    continue
                }
                val eval = TrendDirectionRule.evaluate(
                    candles4h = c4hBySymbol.getValue(r.symbol),
                    candles1d = c1dBySymbol.getValue(r.symbol),
                    asOfMs = r.featureAsOfMs,
                    variant = arm.variant,
                    minAbsSlopePct = arm.floor,
                )
                dirs[r.key] = eval.direction
            }
            armDirection[arm.id] = dirs
        }

        // ---------- pass 1: independent per-point picks over the shared scoreable set ----------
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

        val pass1Picks = HashMap<String, List<ReplayMetrics.StrategyPick>>()
        for (arm in arms) {
            pass1Picks[arm.id] = scoreable.map { (row, pt) -> pickFor(pt, armDirection.getValue(arm.id)[row.key]) }
        }
        pass1Picks[ARM_COMMITTEE] = scoreable.map { (row, darkPt) ->
            val obs = committeeObs.getValue(row.key)
            val cmtPt = obs.point
            if (obs.direction == null || cmtPt == null) {
                // Missing/abstained/unscoreable committee row → 0R at the DARK key/day (paired-complete).
                ReplayMetrics.StrategyPick(darkPt.pointKey, darkPt.symbol, darkPt.utcDay, null, 0.0, 0.0, false)
            } else {
                val simmed = cmtPt.simFor(obs.direction)
                ReplayMetrics.StrategyPick(
                    pointId = darkPt.pointKey, // keyed by the SHARED key for pairing
                    symbol = darkPt.symbol,
                    utcDay = darkPt.utcDay,    // dark UTC day = the pair's block key
                    direction = simmed?.let { obs.direction.name },
                    r = simmed?.horizonRealized?.rMultiple ?: 0.0,
                    netPnlPct = simmed?.horizonRealized?.netPnlPct ?: 0.0,
                    unresolved = simmed?.horizonRealized?.unresolved ?: false,
                )
            }
        }
        pass1Picks[ARM_NOACTION] = scoreable.map { (_, pt) ->
            ReplayMetrics.StrategyPick(pt.pointKey, pt.symbol, pt.utcDay, null, 0.0, 0.0, false)
        }

        // ---------- pass 2: chronological per arm ----------
        val chrono = ChronologicalReplaySimulator(args.profile)
        val scoreablePoints = scoreable.values.toList()
        val chronoResults = HashMap<String, ChronologicalReplaySimulator.ChronoArmResult>()
        for (arm in arms) {
            val dirs = armDirection.getValue(arm.id)
            chronoResults[arm.id] = chrono.run(arm.id, scoreablePoints, { p -> dirs[p.pointKey] }, MarketChronoEntry)
        }
        run { // committee chrono: its OWN points/timing; keys stay shared for accounting
            val cmtPoints = scoreable.mapNotNull { (row, _) -> committeeObs.getValue(row.key).point }
            val dirByCmtKey = scoreable.mapNotNull { (row, _) ->
                val obs = committeeObs.getValue(row.key)
                obs.point?.let { it.pointKey to obs.direction }
            }.toMap()
            chronoResults[ARM_COMMITTEE] = chrono.run(ARM_COMMITTEE, cmtPoints, { p -> dirByCmtKey[p.pointKey] }, MarketChronoEntry)
        }

        // ---------- halves (SELECT on H1 only, then CONFIRM the frozen winner on H2) ----------
        val days = scoreablePoints.map { it.utcDay }.distinct().sorted()
        val h1Days = days.take(days.size / 2).toSet()
        val h1Points = scoreablePoints.filter { it.utcDay in h1Days }
        val h2Points = scoreablePoints.filter { it.utcDay !in h1Days }
        fun chronoOn(armId: String, pts: List<ReplayForwardSimulator.PreparedPoint>): ChronologicalReplaySimulator.ChronoArmResult {
            val dirs = armDirection.getValue(armId)
            return chrono.run(armId, pts, { p -> dirs[p.pointKey] }, MarketChronoEntry)
        }
        fun chronoCommitteeOn(keys: Set<String>): ChronologicalReplaySimulator.ChronoArmResult {
            val pts = scoreable.entries.filter { it.key.key in keys }.mapNotNull { committeeObs.getValue(it.key.key).point }
            val dirByCmtKey = scoreable.keys.mapNotNull { row ->
                val obs = committeeObs.getValue(row.key)
                obs.point?.let { it.pointKey to obs.direction }
            }.toMap()
            return chrono.run(ARM_COMMITTEE, pts, { p -> dirByCmtKey[p.pointKey] }, MarketChronoEntry)
        }

        val h1Keys = scoreable.entries.filter { it.value.utcDay in h1Days }.map { it.key.key }.toSet()
        val h2Keys = scoreable.entries.filter { it.value.utcDay !in h1Days }.map { it.key.key }.toSet()
        val alwaysH1 = chronoOn(ARM_ALWAYS, h1Points)
        val alwaysH2 = chronoOn(ARM_ALWAYS, h2Points)
        val committeeH1 = chronoCommitteeOn(h1Keys)
        val committeeH2 = chronoCommitteeOn(h2Keys)

        // ---------- H1 SELECTION — frozen BEFORE any H2 or full-window read (Codex review P0):
        // the winner is chosen from H1 chronological netR alone, with the registered 1e-9 tie
        // epsilon then fewer-H1-trades then lexicographic arm id. Candidates failing H1 are out;
        // H2 and the full window may only CONFIRM or REJECT the single frozen winner.
        val candidates = arms.filter { it.id != ARM_ALWAYS && !it.sensitivity }
        data class H1Score(val arm: ArmDef, val h1: ChronologicalReplaySimulator.ChronoArmResult)
        val h1Scores = candidates.map { H1Score(it, chronoOn(it.id, h1Points)) }
        val h1Eligible = h1Scores.filter { it.h1.netR > 0.0 }
        // Tie handling is BAND-based, not pairwise (a pairwise epsilon comparator is non-transitive
        // and can cycle across three close scores — Codex round-2 P1): take the max H1 netR, form
        // its epsilon band, then break ties by fewer H1 trades → lexicographic arm id.
        val winner = h1Eligible.maxOfOrNull { it.h1.netR }?.let { top ->
            h1Eligible
                .filter { top - it.h1.netR <= RANK_TIE_EPSILON }
                .sortedWith(compareBy({ it.h1.trades.size }, { it.arm.id }))
                .first()
        }

        // ---------- CONFIRMATION — evaluated on the FROZEN winner only ----------
        val alwaysPicks = pass1Picks.getValue(ARM_ALWAYS)
        val committeePicks = pass1Picks.getValue(ARM_COMMITTEE)
        val alwaysChrono = chronoResults.getValue(ARM_ALWAYS)
        val committeeChrono = chronoResults.getValue(ARM_COMMITTEE)
        val winnerClauses: List<Pair<String, Boolean>> = winner?.let { w ->
            val res = chronoResults.getValue(w.arm.id)
            val picks = pass1Picks.getValue(w.arm.id)
            val vsAlways = ReplayMetrics.strategyPairedDelta(w.arm.id, ARM_ALWAYS, picks, alwaysPicks)
            val vsCmt = ReplayMetrics.strategyPairedDelta(w.arm.id, ARM_COMMITTEE, picks, committeePicks)
            val h2 = chronoOn(w.arm.id, h2Points)
            listOf(
                "full-window chrono netR > 0" to (res.netR > 0.0),
                "PF >= $MIN_PF (v2 OEC floor)" to (res.pfExecuted.isFinite() && res.pfExecuted >= MIN_PF),
                "paired LB > 0 vs always-trade" to (vsAlways.ciLowerBound > 0.0),
                "paired LB > 0 vs committee-observed" to (vsCmt.ciLowerBound > 0.0),
                "!lowBlockN (>= ${ReplayMetrics.MIN_UNIQUE_DAYS} UTC days)" to (!vsAlways.lowBlockN && !vsCmt.lowBlockN),
                ">= $MIN_TRADES executed trades" to (res.trades.size >= MIN_TRADES),
                "maxDD <= both baselines" to
                    (res.maxDrawdownR <= alwaysChrono.maxDrawdownR + 1e-9 && res.maxDrawdownR <= committeeChrono.maxDrawdownR + 1e-9),
                "H2 chrono netR > 0 (confirmation)" to (h2.netR > 0.0),
                // Chronological half-deltas vs BOTH baselines (occupancy/cooldown/halt effects INCLUDED —
                // pass-1 independent deltas cannot stand in for the deployable confirmation).
                "chrono Δ vs always > 0 in BOTH halves" to
                    (w.h1.netR - alwaysH1.netR > 0.0 && h2.netR - alwaysH2.netR > 0.0),
                "chrono Δ vs committee > 0 in BOTH halves" to
                    (w.h1.netR - committeeH1.netR > 0.0 && h2.netR - committeeH2.netR > 0.0),
            )
        } ?: emptyList()
        val winnerConfirms = winner != null && winnerClauses.all { it.second }
        val provisional = skipCounts.containsKey(ReplayForwardSimulator.SkipReason.IMMATURE_HORIZON)

        // ---------- report ----------
        report.appendLine("## Population")
        report.appendLine("- dark TREND rows: ${darkAll.size} total; ${rows.size} in cohort window; $outOfWindow outside")
        report.appendLine("- scoreable: ${scoreable.size}; skipped: $skipCounts")
        report.appendLine("- committee comparator: missing rows $committeeMissing (scored 0R, gate-suppressed cycles — expected), unscoreable $committeeUnscoreable")
        val trendFps = symbols.joinToString(" ") { s ->
            "$s[${ReplayForwardSimulator.fingerprintOf("4h", c4hBySymbol.getValue(s))} " +
                "${ReplayForwardSimulator.fingerprintOf("1d", c1dBySymbol.getValue(s))}]"
        }
        report.appendLine("- kline windows: ${forward.klineFingerprint()} | trend: $trendFps")
        report.appendLine(
            "- parity audit (full-rule replay on EVERY row; asymmetric slope evidence fails closed): " +
                "$parityChecked slope-checked, $parityConsistentNoRead consistent no-reads, " +
                "max |drift| ${"%.8f".format(maxDriftPct)} %/candle (tolerance $PARITY_SLOPE_TOLERANCE_PCT) — PASS",
        )
        report.appendLine(
            "- explained no-reads (null direction+slope WITH journal reason; ALL arms forced 0R at these " +
                "points — registered amendment 2026-07-27; fail-closed cap $explainedNoReadCap): " +
                "${explainedNoReads.size}${if (explainedNoReads.isEmpty()) "" else " — $explainedNoReads"}",
        )
        if (provisional) report.appendLine("- **PROVISIONAL: immature rows present — re-run after the cohort matures (cohortThrough + ${args.horizonHours}h).**")
        report.appendLine()
        report.appendLine("## Arms (pass 1 independent | pass 2 chronological)")
        report.appendLine("| arm | trades | netR(p1) | netR(chrono) | PF(chrono) | win%(chrono) | maxDD(R) | suppressed |")
        report.appendLine("|---|---|---|---|---|---|---|---|")
        val allArmIds = arms.map { it.id } + ARM_COMMITTEE + ARM_NOACTION
        for (id in allArmIds) {
            val p1 = pass1Picks[id]?.let { ReplayMetrics.summarizeStrategy(id, it) }
            val ch = chronoResults[id]
            report.appendLine(
                "| $id | ${ch?.trades?.size ?: 0} | ${p1?.netR?.fmt() ?: "-"} | ${ch?.netR?.fmt() ?: "-"} | " +
                    "${ch?.pfExecuted?.fmt() ?: "-"} | ${ch?.executedWinRatePct?.fmt() ?: "-"} | ${ch?.maxDrawdownR?.fmt() ?: "-"} | " +
                    "${ch?.suppressionCounts ?: "-"} |",
            )
        }
        report.appendLine()
        report.appendLine("## H1 selection (frozen before H2/full-window; FOUR_HOUR floor=0 ≡ $ARM_ALWAYS, excluded)")
        report.appendLine("| candidate | H1 netR | H1 trades | H1-eligible (netR>0) |")
        report.appendLine("|---|---|---|---|")
        for (s in h1Scores.sortedByDescending { it.h1.netR }) {
            report.appendLine("| ${s.arm.id} | ${s.h1.netR.fmt()} | ${s.h1.trades.size} | ${if (s.h1.netR > 0.0) "yes" else "no"} |")
        }
        report.appendLine()
        if (winner != null) {
            report.appendLine(
                "**H1 WINNER (frozen): ${winner.arm.id}** (variant=${winner.arm.variant}, floor=${winner.arm.floor}; " +
                    "tie epsilon $RANK_TIE_EPSILON → fewer H1 trades → lexicographic). Confirmation clauses:",
            )
            for ((clause, ok) in winnerClauses) report.appendLine("- [${if (ok) "x" else " "}] $clause")
        } else {
            report.appendLine("**No H1-eligible candidate** (no arm with H1 chrono netR > 0).")
        }
        report.appendLine()
        val status = when {
            provisional -> "GATE_B_PROVISIONAL (immature cohort — NOT result-bearing)"
            winner == null -> "GATE_B_FAIL (no H1-eligible candidate)"
            !winnerConfirms -> "GATE_B_FAIL (H1 winner ${winner.arm.id} did NOT confirm on H2/full-window)"
            else -> "GATE_B_PASS_PENDING_GATE_A — FREEZE candidate: ${winner.arm.id} " +
                "(variant=${winner.arm.variant}, floor=${winner.arm.floor})"
        }
        report.appendLine("## STATUS: $status")
        report.appendLine()
        report.appendLine(
            "> Chronological fidelity: clean/flat start; reversals occupancy-suppressed (reversalShadowMode=true echoed); " +
                "sizing fixed 1R (margin/leverage analytically non-binding for the current universe — reported, not modeled); " +
                "daily/weekly halts in R-space (1R = maxRiskPerTradePercent of portfolio); halves are INDEPENDENT " +
                "clean-state windows (no half bootstrap LBs — 7d halves violate MIN_UNIQUE_DAYS, the Loop-34 lesson).",
        )
        return report.toString()
    }

    private fun Double.fmt(): String = "%.3f".format(this)

    companion object {
        const val ARM_ALWAYS = "always_trade_4h"
        const val ARM_COMMITTEE = "committee_observed"
        const val ARM_NOACTION = "noaction_floor"

        /** Pre-registered live==replay slope tolerance (%/candle). Exceeding it fails a primary run CLOSED. */
        const val PARITY_SLOPE_TOLERANCE_PCT = 1e-4

        /**
         * Registered cap on EXPLAINED no-reads (2026-07-27 amendment): more than this fraction of
         * the cohort (min 1 row) fails a primary run closed — per-row explanations must stay rare.
         */
        const val EXPLAINED_NO_READ_CAP_FRACTION = 0.01

        /** The Loop-37-registered PRIMARY floor grid — PINNED; CLI can only add `_SENS` arms. */
        val PRIMARY_FLOORS = listOf(0.0, 0.05, 0.1)

        /** Registered H1-ranking tie epsilon (netR closer than this = a tie → fewer trades → lex id). */
        const val RANK_TIE_EPSILON = 1e-9

        const val MIN_PF = 1.3
        const val MIN_TRADES = 30
        private const val KLINE_SLACK = 6
    }
}
