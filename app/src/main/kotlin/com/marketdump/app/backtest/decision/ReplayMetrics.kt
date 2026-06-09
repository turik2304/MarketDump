package com.marketdump.app.backtest.decision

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
    const val MS_PER_DAY = 86_400_000L
    const val MIN_UNIQUE_DAYS = 10        // fewer unique UTC days ⇒ block bootstrap too thin to trust
    const val MIN_RETENTION_PCT = 70.0
    const val MIN_PF_EXECUTED = 1.2

    /** One scored, scoreable case (zero-stop cases are excluded upstream, so [realizedR] is well-defined). */
    data class ScoredCase(
        val case: ReplayCase,
        val action: ReplayAction,
        val realizedR: Double,
        val features: ReplayFeatureSet,
        val utcDay: Long,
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
     * 2.5th-percentile lower bound of the bootstrapped MEAN ΔR.
     */
    fun pairedBootstrap(pairable: List<ScoredCase>): BootstrapCi {
        if (pairable.isEmpty()) return BootstrapCi(0.0, 0.0, 0)
        val meanDelta = pairable.sumOf { it.deltaR } / pairable.size
        val byDay: Map<Long, List<Double>> = pairable.groupBy({ it.utcDay }, { it.deltaR })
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
        return BootstrapCi(lower, meanDelta, pairable.size)
    }
}
