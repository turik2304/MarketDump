package com.marketdump.app.backtest.decision

import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Paired baseline-vs-candidate scoring for the subtractive entry-filter replay. Pure (no klines, no IO) so
 * it is fully unit-testable. Reuses the UTC-day block-bootstrap shape of `ExitSweepRunner.pairedDeltaCi`
 * (seed=42, B=1000, 2.5%ile lower bound), but on per-trade Δ R-multiple.
 *
 * Scoring is SUBTRACTIVE: every case is a TAKEN trade with a realized outcome. The baseline keeps all
 * realized R; the candidate keeps realized R for retained trades and 0 for vetoed trades. So
 * `deltaR = candidateR - baselineR` is 0 (kept) or `-realizedR` (vetoed). A filter that removes net losers
 * yields a positive Δ.
 */
internal object ReplayMetrics {

    const val BOOTSTRAP_B = 1000
    const val BOOTSTRAP_SEED = 42L
    const val CI_LOWER_PCTL = 0.025
    const val CI_UPPER_PCTL = 0.975
    const val MS_PER_DAY = 86_400_000L
    const val MIN_UNIQUE_DAYS = 10        // fewer unique UTC days ⇒ block bootstrap too thin to trust
    const val MIN_RETENTION_PCT = 70.0
    const val MIN_PF_EXECUTED = 1.2

    // --- RAG memory (report-only diagnostics; never affect the gate) ---
    const val MIN_NEIGHBORS_FOR_SIGNAL = 3  // a query needs >= this many neighbors to count as "min-neighbors"
    const val ADVERSE_AVG_R = -0.5          // "bad-memory warning": aggregate avg-R adverse enough to flag

    /** One scored, scoreable case (zero-stop cases are excluded upstream, so [realizedR] is well-defined). */
    data class ScoredCase(
        val case: ReplayCase,
        val action: ReplayAction,
        val realizedR: Double,
        val features: ReplayFeatureSet,
        val utcDay: Long,
        /** Non-null only for memory-policy runs: the as-of retrieved memory for this case (report-only). */
        val memoryLookup: MemoryLookup? = null,
    ) {
        val kept: Boolean get() = action is ReplayAction.TakeRecorded
        val vetoed: Boolean get() = action is ReplayAction.Veto
        val candidateR: Double get() = if (vetoed) 0.0 else realizedR
        val deltaR: Double get() = candidateR - realizedR // 0 if kept, -realizedR if vetoed
    }

    data class BootstrapCi(val lowerBound: Double, val meanDelta: Double, val commonN: Int)

    data class ReplayResult(
        val baselineN: Int,
        val retainedN: Int,
        val vetoedN: Int,
        val directionChangeN: Int, // excluded from paired stats (unscoreable from a realized outcome)
        val baselineNetR: Double,
        val candidateNetR: Double,
        val deltaNetRTotal: Double,
        val deltaMeanR: Double,
        val ci: BootstrapCi,
        val pfExecuted: Double,
        val expectancyExecuted: Double,
        val expectancyAll: Double,
        val retentionPct: Double,
        val avgMaePctExecuted: Double?,
        val uniqueUtcDays: Int,
        val lowBlockN: Boolean,
        val statisticalPass: Boolean,
        // Eval-only: this harness can NEVER authorize a live/promotion change, regardless of statistics.
        val promotionEligible: Boolean = false,
        val liveEligible: Boolean = false,
    )

    /** Pairable = everything except DirectionChange (unscoreable from a realized long/short outcome). */
    fun evaluate(scored: List<ScoredCase>): ReplayResult {
        val pairable = scored.filter { it.action !is ReplayAction.DirectionChange }
        val directionChangeN = scored.size - pairable.size
        val kept = pairable.filter { it.kept }
        val vetoed = pairable.filter { it.vetoed }

        val baselineNetR = pairable.sumOf { it.realizedR }
        val candidateNetR = pairable.sumOf { it.candidateR }
        val deltaNetRTotal = candidateNetR - baselineNetR
        val deltaMeanR = if (pairable.isNotEmpty()) pairable.sumOf { it.deltaR } / pairable.size else 0.0

        // PF over RETAINED trades only, on realized pnl% (economic): grossWin / |grossLoss|.
        val keptPnls = kept.map { it.case.outcome.pnlPercent }
        val grossWin = keptPnls.filter { it > 0.0 }.sum()
        val grossLoss = keptPnls.filter { it <= 0.0 }.sum() // <= 0
        val pfExecuted = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }

        val retentionPct = if (pairable.isNotEmpty()) kept.size.toDouble() / pairable.size * 100.0 else 0.0
        val maes = kept.mapNotNull { it.case.outcome.maxDrawdownPercent }
        val avgMae = if (maes.isNotEmpty()) maes.average() else null

        val ci = pairedBootstrap(pairable)
        val uniqueDays = pairable.map { it.utcDay }.toSet().size
        val lowBlockN = uniqueDays < MIN_UNIQUE_DAYS

        // A veto-everything filter must not pass via an infinite PF (no retained losers = no risk taken):
        // require a FINITE PF, plus a positive bootstrapped Δ lower bound and adequate retention + blocks.
        val statisticalPass = !lowBlockN &&
            ci.lowerBound > 0.0 &&
            pfExecuted.isFinite() && pfExecuted >= MIN_PF_EXECUTED &&
            retentionPct >= MIN_RETENTION_PCT

        return ReplayResult(
            baselineN = pairable.size,
            retainedN = kept.size,
            vetoedN = vetoed.size,
            directionChangeN = directionChangeN,
            baselineNetR = baselineNetR,
            candidateNetR = candidateNetR,
            deltaNetRTotal = deltaNetRTotal,
            deltaMeanR = deltaMeanR,
            ci = ci,
            pfExecuted = pfExecuted,
            expectancyExecuted = if (kept.isNotEmpty()) candidateNetR / kept.size else 0.0,
            expectancyAll = if (pairable.isNotEmpty()) candidateNetR / pairable.size else 0.0,
            retentionPct = retentionPct,
            avgMaePctExecuted = avgMae,
            uniqueUtcDays = uniqueDays,
            lowBlockN = lowBlockN,
            statisticalPass = statisticalPass,
        )
    }

    /**
     * Paired Δ(candidate − baseline) per-trade R, bootstrapped by resampling UTC entry-DAYS (block
     * bootstrap → respects intra-day autocorrelation), deterministic via [BOOTSTRAP_SEED]. Returns the
     * 2.5th-percentile lower bound of the bootstrapped MEAN ΔR. Delegates to [blockBootstrapLowerBound]
     * (same seed/order ⇒ byte-identical to the pre-refactor result).
     */
    fun pairedBootstrap(pairable: List<ScoredCase>): BootstrapCi =
        blockBootstrapLowerBound(pairable.map { it.utcDay to it.deltaR })

    /**
     * Generic UTC-day block bootstrap over (utcDay, delta) pairs — the shared core for BOTH the subtractive
     * paired gate ([pairedBootstrap]) and the horse-race paired arm deltas ([pairedArmDelta]). Groups deltas
     * by UTC entry-day, resamples DAYS with replacement (B=[BOOTSTRAP_B], seed=[BOOTSTRAP_SEED]) so intra-day
     * autocorrelation is respected, and returns the 2.5th-percentile lower bound of the bootstrapped mean.
     * Deterministic.
     */
    fun blockBootstrapLowerBound(dayDeltas: List<Pair<Long, Double>>): BootstrapCi {
        if (dayDeltas.isEmpty()) return BootstrapCi(0.0, 0.0, 0)
        val meanDelta = dayDeltas.sumOf { it.second } / dayDeltas.size
        val byDay: Map<Long, List<Double>> = dayDeltas.groupBy({ it.first }, { it.second })
        val days = byDay.keys.sorted()
        val rng = Random(BOOTSTRAP_SEED)
        val means = DoubleArray(BOOTSTRAP_B) {
            var sum = 0.0
            var cnt = 0
            repeat(days.size) {
                val d = days[rng.nextInt(days.size)]
                for (v in byDay.getValue(d)) {
                    sum += v
                    cnt++
                }
            }
            if (cnt > 0) sum / cnt else 0.0
        }
        means.sort()
        val lower = means[(CI_LOWER_PCTL * BOOTSTRAP_B).toInt().coerceIn(0, BOOTSTRAP_B - 1)]
        return BootstrapCi(lower, meanDelta, dayDeltas.size)
    }

    // --- Restraint / value-of-gate (Increment 2, eval-only) ---
    // The restraint measure is a SINGLE population (rejected directional rows), not a paired arm. We report two
    // two-sided bootstrap CIs: (a) mean R per rejected trade (block bootstrap over rejection-active days), and
    // (b) the PERIOD policy total ΔR(P_all−P_gate) = Σ rejected R, bootstrapped over the FULL considered-day
    // universe (taken ∪ rejected days, 0 on non-rejection days) so the total is not conditional on active days.

    /** Two-sided bootstrap CI (2.5/97.5%ile) around a point estimate computed over [n] units. */
    data class TwoSidedCi(val lower: Double, val point: Double, val upper: Double, val n: Int)

    /**
     * Mean R per rejected trade, two-sided. Block bootstrap over UTC entry-days (resample days, pool their rows,
     * take the mean); deterministic given [seed] (default [BOOTSTRAP_SEED]). [dayRs] = (utcDay, R) per scoreable
     * rejected row.
     */
    fun restraintMeanCi(dayRs: List<Pair<Long, Double>>, seed: Long = BOOTSTRAP_SEED): TwoSidedCi {
        if (dayRs.isEmpty()) return TwoSidedCi(0.0, 0.0, 0.0, 0)
        val point = dayRs.sumOf { it.second } / dayRs.size
        val byDay: Map<Long, List<Double>> = dayRs.groupBy({ it.first }, { it.second })
        val days = byDay.keys.sorted()
        val rng = Random(seed)
        val means = DoubleArray(BOOTSTRAP_B) {
            var sum = 0.0
            var cnt = 0
            repeat(days.size) {
                val d = days[rng.nextInt(days.size)]
                for (v in byDay.getValue(d)) {
                    sum += v
                    cnt++
                }
            }
            if (cnt > 0) sum / cnt else 0.0
        }
        means.sort()
        return TwoSidedCi(pctl(means, CI_LOWER_PCTL), point, pctl(means, CI_UPPER_PCTL), dayRs.size)
    }

    /**
     * PERIOD policy total ΔR (= Σ rejected R), two-sided, bootstrapped over the FULL considered-day universe so
     * it is NOT conditional on rejection-active days (Codex). [consideredDays] = every UTC day in the fixture
     * (taken ∪ in-scope rejected); [rejectedRByDay] = summed rejected R per day (absent day ⇒ 0). Resamples
     * |consideredDays| days with replacement and sums their per-day totals; deterministic given [seed].
     */
    fun restraintDaySumCi(
        consideredDays: List<Long>,
        rejectedRByDay: Map<Long, Double>,
        seed: Long = BOOTSTRAP_SEED,
    ): TwoSidedCi {
        if (consideredDays.isEmpty()) return TwoSidedCi(0.0, 0.0, 0.0, 0)
        val dayTotals = consideredDays.map { rejectedRByDay[it] ?: 0.0 }
        val point = dayTotals.sum()
        val rng = Random(seed)
        val sums = DoubleArray(BOOTSTRAP_B) {
            var s = 0.0
            repeat(dayTotals.size) { s += dayTotals[rng.nextInt(dayTotals.size)] }
            s
        }
        sums.sort()
        return TwoSidedCi(pctl(sums, CI_LOWER_PCTL), point, pctl(sums, CI_UPPER_PCTL), consideredDays.size)
    }

    private fun pctl(sorted: DoubleArray, p: Double): Double =
        sorted[(p * BOOTSTRAP_B).toInt().coerceIn(0, BOOTSTRAP_B - 1)]

    /**
     * REPORT-ONLY retrieval + calibration metrics for a RAG-memory run (cases carrying a
     * [ScoredCase.memoryLookup]). Returns null for non-memory runs. Does NOT touch [ReplayResult] or the gate —
     * at N=31 this is purely diagnostic ("is there a SIGN of signal?"), never a decision.
     */
    data class MemoryCoverage(
        val queries: Int,
        val queriesWithAnyNeighbor: Int,
        val queriesWithMinNeighbors: Int,
        val coveragePct: Double,
        val avgNeighbors: Double,
        val totalEligible: Int,
        val excludedByFutureClose: Int,
        val excludedByFutureCreated: Int,
        val excludedTooFewFeatures: Int,
        /** Over covered cases: fraction where sign(neighbor avg-R) == sign(realized R). Null if none covered. */
        val signAgreementPct: Double?,
        /** Pearson corr(neighbor avg-R, realized R) over covered cases. Null if < 2 covered or zero variance. */
        val neighborRVsRealizedCorr: Double?,
        /** Fraction of queries with strong-adverse memory (>= MIN_NEIGHBORS_FOR_SIGNAL neighbors, avg-R <= ADVERSE_AVG_R). */
        val badMemoryWarnRatePct: Double,
        /** Mean(agreeing-provider confidence − neighbor empirical win-rate) over covered cases; + = overconfident. Null if none. */
        val calibrationGap: Double?,
    )

    private data class Queried(val lookup: MemoryLookup, val realizedR: Double, val avgConfidence: Double?)
    private data class Covered(val aggregate: ExperienceAggregate, val realizedR: Double, val avgConfidence: Double?)

    fun memoryCoverage(scored: List<ScoredCase>): MemoryCoverage? {
        // (lookup, realizedR, agreeing-provider confidence) for every case that ran a memory query.
        val queried = scored.mapNotNull { sc ->
            val lk = sc.memoryLookup ?: return@mapNotNull null
            Queried(lk, sc.realizedR, sc.features[FeatureKey.AVG_CONFIDENCE])
        }
        if (queried.isEmpty()) return null
        // covered = queries whose memory has >= 1 neighbor (aggregate present).
        val covered = queried.mapNotNull { q -> q.lookup.aggregate?.let { Covered(it, q.realizedR, q.avgConfidence) } }

        // Does neighbor avg-R track the realized R (sign + correlation) over the covered cases?
        val pairs = covered.map { it.aggregate.avgR to it.realizedR }
        val signAgreementPct = if (pairs.isNotEmpty()) {
            pairs.count { (nr, rr) -> sgn(nr) == sgn(rr) }.toDouble() / pairs.size * 100.0
        } else {
            null
        }
        // Provider agreeing-confidence vs the memory's empirical win-rate (the overconfidence axis).
        val calib = covered.mapNotNull { c -> c.avgConfidence?.let { it - c.aggregate.winRate } }
        val badWarn = covered.count { it.aggregate.neighborCount >= MIN_NEIGHBORS_FOR_SIGNAL && it.aggregate.avgR <= ADVERSE_AVG_R }

        return MemoryCoverage(
            queries = queried.size,
            queriesWithAnyNeighbor = covered.size,
            queriesWithMinNeighbors = queried.count { (it.lookup.aggregate?.neighborCount ?: 0) >= MIN_NEIGHBORS_FOR_SIGNAL },
            coveragePct = covered.size.toDouble() / queried.size * 100.0,
            avgNeighbors = queried.map { it.lookup.neighbors.size.toDouble() }.average(),
            totalEligible = queried.sumOf { it.lookup.eligibleCount },
            excludedByFutureClose = queried.sumOf { it.lookup.excludedByFutureClose },
            excludedByFutureCreated = queried.sumOf { it.lookup.excludedByFutureCreated },
            excludedTooFewFeatures = queried.sumOf { it.lookup.excludedTooFewFeatures },
            signAgreementPct = signAgreementPct,
            neighborRVsRealizedCorr = pearson(pairs.map { it.first }, pairs.map { it.second }),
            badMemoryWarnRatePct = badWarn.toDouble() / queried.size * 100.0,
            calibrationGap = if (calib.isNotEmpty()) calib.average() else null,
        )
    }

    /**
     * Win/loss split of the trades a subtractive policy DROPPED (vetoed) — the cost side of the gate. A discount
     * that beats the binary veto should drop FEWER winners (the Loop-32 veto sacrificed 4 of 10). Pure; testable.
     */
    data class DropAudit(val droppedWinners: Int, val droppedLosers: Int, val total: Int)

    fun dropAudit(scored: List<ScoredCase>): DropAudit {
        val dropped = scored.filter { it.vetoed }
        val winners = dropped.count { it.realizedR > 0.0 }
        return DropAudit(droppedWinners = winners, droppedLosers = dropped.size - winners, total = dropped.size)
    }

    /**
     * Drop audit split by the trade's taken direction — for `trend-align` (Loop 34), where the probe showed the
     * LONG side is a clean cut but the SHORT side is a near-wash. Makes the per-side winner-sacrifice visible. Pure.
     */
    data class DropAuditByDirection(
        val longDroppedWinners: Int,
        val longDroppedLosers: Int,
        val shortDroppedWinners: Int,
        val shortDroppedLosers: Int,
    ) {
        val longTotal: Int get() = longDroppedWinners + longDroppedLosers
        val shortTotal: Int get() = shortDroppedWinners + shortDroppedLosers
    }

    fun dropAuditByDirection(scored: List<ScoredCase>): DropAuditByDirection {
        val dropped = scored.filter { it.vetoed }
        fun side(dir: String) = dropped.filter { it.case.direction.equals(dir, ignoreCase = true) }
        val longs = side("LONG")
        val shorts = side("SHORT")
        return DropAuditByDirection(
            longDroppedWinners = longs.count { it.realizedR > 0.0 },
            longDroppedLosers = longs.count { it.realizedR <= 0.0 },
            shortDroppedWinners = shorts.count { it.realizedR > 0.0 },
            shortDroppedLosers = shorts.count { it.realizedR <= 0.0 },
        )
    }

    private fun sgn(v: Double): Int = when {
        v > 0.0 -> 1
        v < 0.0 -> -1
        else -> 0
    }

    /** Pearson correlation; null if fewer than 2 points or either series has zero variance. */
    private fun pearson(xs: List<Double>, ys: List<Double>): Double? {
        if (xs.size < 2) return null
        val mx = xs.average()
        val my = ys.average()
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - mx
            val dy = ys[i] - my
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        if (sxx <= 0.0 || syy <= 0.0) return null
        return sxy / sqrt(sxx * syy)
    }

    // --- Horse-race (null-baseline) arm metrics (eval-only) ---
    // The horse race is NOT subtractive: each arm GENERATES its own entry direction at the same timestamp and
    // is simulated through the identical exit geometry + cost model, so we compare INDEPENDENT per-arm R series
    // (and paired Δ between arms), not keep/veto over a single recorded outcome.

    /**
     * One arm's realized result at ONE entry; all arms share the same entry/exit geometry/cost, so only the
     * direction varies. [r]/[netPnlPct] are null when the arm is unscoreable AT THIS ENTRY (e.g. B1 with a
     * flat/None 4h slope) — such cases are excluded from THAT arm's summary and from any paired delta that
     * involves it (Codex P2: per-comparison common set). [direction] is "LONG"/"SHORT"/null (kept as String
     * so this pure metrics object stays free of core-model deps).
     */
    data class ArmTrade(
        val decisionId: String,
        val symbol: String,
        val utcDay: Long,
        val direction: String?,
        val r: Double?,
        val netPnlPct: Double?,
        val win: Boolean,
        val unresolved: Boolean,
        val skippedReason: String?,
    )

    data class ArmSummary(
        val armName: String,
        val scoreableN: Int,
        val skippedN: Int,
        val wins: Int,
        val winRatePct: Double,
        val netR: Double,
        val avgR: Double,
        val pf: Double,
        val unresolvedN: Int,
    )

    data class PairedDelta(
        val armName: String,
        val vsArmName: String,
        val commonN: Int,
        val uniqueUtcDays: Int,
        val lowBlockN: Boolean,
        val meanDeltaR: Double,
        val ciLowerBound: Double,
    )

    /** Per-arm aggregate over its scoreable entries (PF on net pnl%, win-rate/avg-R on the R series). */
    fun summarizeArm(armName: String, trades: List<ArmTrade>): ArmSummary {
        val scoreable = trades.filter { it.r != null }
        val pnls = scoreable.mapNotNull { it.netPnlPct }
        val grossWin = pnls.filter { it > 0.0 }.sum()
        val grossLoss = pnls.filter { it <= 0.0 }.sum() // <= 0
        val pf = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val wins = scoreable.count { it.win }
        val netR = scoreable.sumOf { it.r ?: 0.0 }
        return ArmSummary(
            armName = armName,
            scoreableN = scoreable.size,
            skippedN = trades.size - scoreable.size,
            wins = wins,
            winRatePct = if (scoreable.isNotEmpty()) wins.toDouble() / scoreable.size * 100.0 else 0.0,
            netR = netR,
            avgR = if (scoreable.isNotEmpty()) netR / scoreable.size else 0.0,
            pf = pf,
            unresolvedN = scoreable.count { it.unresolved },
        )
    }

    /**
     * Paired Δ(champion − baseline) per-entry R over entries scoreable in BOTH arms (matched by decisionId),
     * block-bootstrapped by UTC day. Each comparison keeps its OWN common set + lowBlockN (Codex P2): an entry
     * unscoreable for one arm (e.g. B1 flat slope) is dropped from THIS comparison only, never from the other.
     */
    fun pairedArmDelta(
        championName: String,
        baselineName: String,
        champion: List<ArmTrade>,
        baseline: List<ArmTrade>,
    ): PairedDelta {
        val baseById = baseline.associateBy { it.decisionId }
        val dayDeltas = champion.mapNotNull { c ->
            val b = baseById[c.decisionId] ?: return@mapNotNull null
            val cr = c.r ?: return@mapNotNull null
            val br = b.r ?: return@mapNotNull null
            c.utcDay to (cr - br)
        }
        val ci = blockBootstrapLowerBound(dayDeltas)
        val uniqueDays = dayDeltas.map { it.first }.toSet().size
        return PairedDelta(
            armName = championName,
            vsArmName = baselineName,
            commonN = dayDeltas.size,
            uniqueUtcDays = uniqueDays,
            lowBlockN = uniqueDays < MIN_UNIQUE_DAYS,
            meanDeltaR = ci.meanDelta,
            ciLowerBound = ci.lowerBound,
        )
    }

    // --- Candidate-set (full-decision-space strategy comparison, eval-only Loop 36) ---
    // Each strategy maps every SHARED scoreable point to a direction-or-NoAction; NoAction is a SCORED 0R point
    // (counts in the denominator). The two LONG/SHORT outcomes per point are pre-simulated ONCE, so a strategy is
    // a pure selection over {rLong, rShort, 0}. Distinct from ArmSummary: a NoAction point is scored 0R, NOT
    // "skipped", so pointsN >= tradeN and avgR is reported BOTH per-point and per-trade.

    /** One strategy's decision at one candidate point. NoAction ⇒ [direction] null, [r]/[netPnlPct] 0 (a scored 0R point). */
    data class StrategyPick(
        val pointId: String,
        val symbol: String,
        val utcDay: Long,
        val direction: String?,
        val r: Double,
        val netPnlPct: Double,
        val unresolved: Boolean,
    ) {
        val traded: Boolean get() = direction != null
    }

    data class StrategySummary(
        val name: String,
        val pointsN: Int,
        val tradeN: Int,
        val noActionN: Int,
        val actionRatePct: Double,
        val executedWinRatePct: Double,
        val netR: Double,
        val avgRPerPoint: Double,
        val avgRPerTrade: Double,
        val pfExecuted: Double,
        val unresolvedN: Int,
    )

    /** Aggregate one strategy over the shared point set. netR sums ALL points (NoAction = 0); PF/win over executed only. */
    fun summarizeStrategy(name: String, picks: List<StrategyPick>): StrategySummary {
        val traded = picks.filter { it.traded }
        val wins = traded.count { it.netPnlPct > 0.0 }
        val grossWin = traded.map { it.netPnlPct }.filter { it > 0.0 }.sum()
        val grossLoss = traded.map { it.netPnlPct }.filter { it <= 0.0 }.sum() // <= 0
        val pf = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val netR = picks.sumOf { it.r }
        return StrategySummary(
            name = name,
            pointsN = picks.size,
            tradeN = traded.size,
            noActionN = picks.size - traded.size,
            actionRatePct = if (picks.isNotEmpty()) traded.size.toDouble() / picks.size * 100.0 else 0.0,
            executedWinRatePct = if (traded.isNotEmpty()) wins.toDouble() / traded.size * 100.0 else 0.0,
            netR = netR,
            avgRPerPoint = if (picks.isNotEmpty()) netR / picks.size else 0.0,
            avgRPerTrade = if (traded.isNotEmpty()) netR / traded.size else 0.0,
            pfExecuted = pf,
            unresolvedN = traded.count { it.unresolved },
        )
    }

    /** A paired strategy contrast over the SHARED point set: BOTH the total economic ΔnetR and the mean ΔR + bootstrap LB. */
    data class StrategyPairedDelta(
        val name: String,
        val vsName: String,
        val pointsN: Int,
        val uniqueUtcDays: Int,
        val lowBlockN: Boolean,
        val totalDeltaNetR: Double,
        val meanDeltaR: Double,
        val ciLowerBound: Double,
    )

    /**
     * Paired Δ([name] − [vsName]) per-point R over the shared scoreable points (matched by pointId; both strategies
     * score every point, NoAction = 0R, so the set is complete). Reports the TOTAL ΔnetR (the economic headline,
     * like Loop-30's restraint total) AND the mean ΔR + UTC-day block-bootstrap lower bound (reuses
     * [blockBootstrapLowerBound], so it is byte-identical to the horse-race / subtractive bootstrap).
     */
    fun strategyPairedDelta(
        name: String,
        vsName: String,
        picks: List<StrategyPick>,
        vsPicks: List<StrategyPick>,
    ): StrategyPairedDelta {
        val vsById = vsPicks.associateBy { it.pointId }
        val dayDeltas = picks.mapNotNull { p ->
            val v = vsById[p.pointId] ?: return@mapNotNull null
            p.utcDay to (p.r - v.r)
        }
        val total = dayDeltas.sumOf { it.second }
        val ci = blockBootstrapLowerBound(dayDeltas)
        val uniqueDays = dayDeltas.map { it.first }.toSet().size
        return StrategyPairedDelta(
            name = name,
            vsName = vsName,
            pointsN = dayDeltas.size,
            uniqueUtcDays = uniqueDays,
            lowBlockN = uniqueDays < MIN_UNIQUE_DAYS,
            totalDeltaNetR = total,
            meanDeltaR = ci.meanDelta,
            ciLowerBound = ci.lowerBound,
        )
    }
}
