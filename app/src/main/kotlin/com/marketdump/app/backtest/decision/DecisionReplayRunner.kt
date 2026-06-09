package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.model.SignalDirection
import kotlin.math.abs

/**
 * EVAL-ONLY offline decision-replay engine. For each historical TAKEN trade in the [ReplayFixture] it
 * reconstructs entry-time features (lookahead-safe, public klines), asks the candidate [ReplayPolicy] to
 * keep/veto (the policy sees ONLY features + votes, never the outcome), then scores the subtractive
 * baseline-vs-candidate paired result via [ReplayMetrics]. NEVER touches the prod DB; reads a local fixture.
 *
 * Depends only on a [KlineProvider], so it is unit-testable with a fake provider.
 */
internal class DecisionReplayRunner(klineProvider: KlineProvider) {
    private val featureSvc = ReplayFeatures(klineProvider)

    suspend fun run(fixture: ReplayFixture, policy: ReplayPolicy, prediction: String): ReplayReport {
        val scored = ArrayList<ReplayMetrics.ScoredCase>()
        var zeroStopUnscoreable = 0
        var badDirection = 0
        var missingFeatures = 0

        for (case in fixture.cases) {
            val direction = when (case.direction.uppercase()) {
                "LONG" -> SignalDirection.LONG
                "SHORT" -> SignalDirection.SHORT
                else -> {
                    badDirection++
                    continue
                }
            }
            // Unscoreable trades (no risk distance) are excluded from R metrics and reported, never silently
            // dropped into a favorable subset.
            if (case.entryPrice <= 0.0 || abs(case.entryPrice - case.stopLossPrice) <= 0.0) {
                zeroStopUnscoreable++
                continue
            }
            val riskPct = abs(case.entryPrice - case.stopLossPrice) / case.entryPrice * 100.0
            val realizedR = case.outcome.pnlPercent / riskPct

            val votes = ProviderVotes(case.providers)
            val features = featureSvc.reconstruct(case.symbol, case.entryTimeMs, direction, case.consensusScore, votes)
            if (features[FeatureKey.CI_1H] == null && features[FeatureKey.CI_4H] == null) missingFeatures++

            val action = policy.decide(features, votes)
            scored += ReplayMetrics.ScoredCase(case, action, realizedR, features, case.entryTimeMs / ReplayMetrics.MS_PER_DAY)
        }

        return ReplayReport(
            policyName = policy.name,
            prediction = prediction,
            schemaVersion = fixture.schemaVersion,
            generatedAtUtc = fixture.generatedAtUtc,
            totalCases = fixture.cases.size,
            excludedMissingCycleId = fixture.excludedMissingCycleId,
            zeroStopUnscoreable = zeroStopUnscoreable,
            badDirection = badDirection,
            missingFeatures = missingFeatures,
            scored = scored,
            result = ReplayMetrics.evaluate(scored),
        )
    }
}

/** Rendered, auditable result of one replay run. */
internal data class ReplayReport(
    val policyName: String,
    val prediction: String,
    val schemaVersion: Int,
    val generatedAtUtc: String,
    val totalCases: Int,
    val excludedMissingCycleId: Int?,
    val zeroStopUnscoreable: Int,
    val badDirection: Int,
    val missingFeatures: Int,
    val scored: List<ReplayMetrics.ScoredCase>,
    val result: ReplayMetrics.ReplayResult,
) {
    fun render(): String = buildString {
        val r = result
        appendLine("# Offline Decision-Replay (EVAL-ONLY) — $policyName")
        appendLine()
        appendLine("- prediction (pre-registered): $prediction")
        appendLine("- fixture: schema v$schemaVersion, generated $generatedAtUtc, $totalCases cases")
        appendLine(
            "- skipped/unscoreable: zero-or-invalid-stop=$zeroStopUnscoreable, bad-direction=$badDirection, " +
                "direction-change(unscoreable)=${r.directionChangeN}, missing-CI/ER(features null)=$missingFeatures, " +
                "excluded-by-exporter(no source_cycle_id)=${excludedMissingCycleId ?: "n/a (older fixture)"}",
        )
        appendLine()
        appendLine("## Paired baseline-vs-candidate")
        appendLine("| metric | value |")
        appendLine("|---|---|")
        appendLine("| baselineN (pairable) | ${r.baselineN} |")
        appendLine("| retainedN | ${r.retainedN} |")
        appendLine("| **vetoedN** | **${r.vetoedN}** |")
        appendLine("| retention % | ${fmt(r.retentionPct)} |")
        appendLine("| uniqueUtcDays | ${r.uniqueUtcDays} |")
        appendLine("| lowBlockN (days < ${ReplayMetrics.MIN_UNIQUE_DAYS}) | ${r.lowBlockN} |")
        appendLine("| baseline net-R | ${fmt(r.baselineNetR)} |")
        appendLine("| candidate net-R | ${fmt(r.candidateNetR)} |")
        appendLine("| **deltaNetRTotal** (economic headline) | ${fmt(r.deltaNetRTotal)} |")
        appendLine("| deltaMeanR | ${fmt(r.deltaMeanR)} |")
        appendLine("| deltaMeanR 95% bootstrap LB | ${fmt(r.ci.lowerBound)} |")
        appendLine("| PF_executed | ${pf(r.pfExecuted)} |")
        appendLine("| expectancy (executed) | ${fmt(r.expectancyExecuted)} |")
        appendLine("| expectancy (all) | ${fmt(r.expectancyAll)} |")
        appendLine("| avg MAE% (executed) | ${r.avgMaePctExecuted?.let { fmt(it) } ?: "n/a"} |")
        appendLine("| **statisticalPass** | ${r.statisticalPass} |")
        appendLine("| promotionEligible | ${r.promotionEligible} |")
        appendLine("| liveEligible | ${r.liveEligible} |")
        appendLine()
        appendLine(
            "Gate (pre-registered): deltaMeanR 95% LB > 0 AND PF_executed >= ${ReplayMetrics.MIN_PF_EXECUTED} " +
                "AND retention >= ${ReplayMetrics.MIN_RETENTION_PCT}% AND NOT lowBlockN.",
        )
        appendLine(
            "> A statisticalPass authorizes ONLY a future offline review/replay — NEVER a live behavior " +
                "change (eval-only; promotionEligible/liveEligible are always false).",
        )
        appendLine()
        val vetoed = scored.filter { it.vetoed }
        appendLine("## Veto audit (${vetoed.size} removed; each was a TAKEN trade scored as 0R)")
        if (vetoed.isEmpty()) {
            appendLine("_none_")
        } else {
            appendLine("| decision | symbol | dir | realized R | realized pnl% | reason |")
            appendLine("|---|---|---|---|---|---|")
            for (s in vetoed.sortedBy { it.case.entryTimeMs }) {
                val reason = (s.action as ReplayAction.Veto).reason
                appendLine(
                    "| ${shortId(s.case.decisionId)} | ${s.case.symbol} | ${s.case.direction} | " +
                        "${fmt(s.realizedR)} | ${fmt(s.case.outcome.pnlPercent)} | $reason |",
                )
            }
        }
        appendLine()
        appendLine("## Per-case features (entry-time; CI/ER reconstructed lookahead-safe)")
        appendLine("| decision | symbol | dir | result | realized R | CI_1h | ER_1h | CI_4h | ER_4h | action |")
        appendLine("|---|---|---|---|---|---|---|---|---|---|")
        for (s in scored.sortedBy { it.case.entryTimeMs }) {
            val res = if (s.case.outcome.pnlPercent > 0.0) "WIN" else "LOSS"
            val act = when (s.action) {
                is ReplayAction.TakeRecorded -> "keep"
                is ReplayAction.Veto -> "VETO"
                is ReplayAction.DirectionChange -> "flip"
            }
            appendLine(
                "| ${shortId(s.case.decisionId)} | ${s.case.symbol} | ${s.case.direction} | $res | ${fmt(s.realizedR)} | " +
                    "${feat(s, FeatureKey.CI_1H)} | ${feat(s, FeatureKey.ER_1H)} | " +
                    "${feat(s, FeatureKey.CI_4H)} | ${feat(s, FeatureKey.ER_4H)} | $act |",
            )
        }
    }

    private fun feat(s: ReplayMetrics.ScoredCase, k: FeatureKey): String = s.features[k]?.let { fmt(it) } ?: "--"
    private fun fmt(v: Double): String = if (v.isFinite()) String.format("%.3f", v) else "inf"
    private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)
    private fun shortId(id: String): String = if (id.length > 8) id.substring(0, 8) else id
}
