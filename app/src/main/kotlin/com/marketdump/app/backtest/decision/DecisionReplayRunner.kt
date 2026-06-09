package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.model.SignalDirection
import kotlin.math.abs

/**
 * EVAL-ONLY offline decision-replay engine. For each historical TAKEN trade in the [ReplayFixture] it
 * reconstructs entry-time features (lookahead-safe, public klines), asks the candidate policy to keep/veto
 * (the policy sees ONLY features + votes [+ as-of memory], never the outcome), then scores the subtractive
 * baseline-vs-candidate paired result via [ReplayMetrics]. NEVER touches the prod DB; reads a local fixture.
 *
 * Two policy paths share one feature-reconstruction pass ([prepare]):
 *  - [ReplayPolicy]: the original subtractive entry-filter replay.
 *  - [ReplayMemoryPolicy]: RAG Increment 1 — builds an [ExperienceMemoryIndex] once and hands each case its
 *    AS-OF memory (strict dual no-lookahead cutoff). A report-only memory policy suppresses the paired gate.
 *
 * Depends only on a [KlineProvider], so it is unit-testable with a fake provider.
 */
internal class DecisionReplayRunner(klineProvider: KlineProvider) {
    private val featureSvc = ReplayFeatures(klineProvider)

    /** A scoreable case after feature reconstruction (shared by both run paths). */
    private data class PreparedCase(
        val case: ReplayCase,
        val direction: SignalDirection,
        val realizedR: Double,
        val features: ReplayFeatureSet,
        val utcDay: Long,
    )

    private data class Prepared(
        val cases: List<PreparedCase>,
        val zeroStopUnscoreable: Int,
        val badDirection: Int,
        val missingFeatures: Int,
    )

    /**
     * Reconstruct entry-time features for every scoreable case. Unscoreable trades (bad direction, zero/invalid
     * stop distance) are counted and excluded — never silently folded into a favorable subset.
     */
    private suspend fun prepare(fixture: ReplayFixture): Prepared {
        val prepared = ArrayList<PreparedCase>(fixture.cases.size)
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
            if (case.entryPrice <= 0.0 || abs(case.entryPrice - case.stopLossPrice) <= 0.0) {
                zeroStopUnscoreable++
                continue
            }
            val riskPct = abs(case.entryPrice - case.stopLossPrice) / case.entryPrice * 100.0
            val realizedR = case.outcome.pnlPercent / riskPct

            val votes = ProviderVotes(case.providers)
            val features = featureSvc.reconstruct(case.symbol, case.entryTimeMs, direction, case.consensusScore, votes)
            if (features[FeatureKey.CI_1H] == null && features[FeatureKey.CI_4H] == null) missingFeatures++

            prepared += PreparedCase(case, direction, realizedR, features, case.entryTimeMs / ReplayMetrics.MS_PER_DAY)
        }
        return Prepared(prepared, zeroStopUnscoreable, badDirection, missingFeatures)
    }

    /** Standard subtractive entry-filter replay. */
    suspend fun run(fixture: ReplayFixture, policy: ReplayPolicy, prediction: String): ReplayReport {
        val prep = prepare(fixture)
        val scored = prep.cases.map { pc ->
            val action = policy.decide(pc.features, ProviderVotes(pc.case.providers))
            ReplayMetrics.ScoredCase(pc.case, action, pc.realizedR, pc.features, pc.utcDay)
        }
        return report(policy.name, prediction, fixture, prep, scored, memoryCoverage = null, pairedGateApplicable = true)
    }

    /**
     * RAG-memory replay (Increment 1): reconstruct features for all cases, build the [ExperienceMemoryIndex]
     * ONCE, then hand each case its AS-OF memory (strict dual no-lookahead cutoff) to the [ReplayMemoryPolicy].
     * A report-only policy suppresses the paired Δnet-R gate (the headline is the retrieval/calibration block).
     */
    suspend fun run(fixture: ReplayFixture, policy: ReplayMemoryPolicy, prediction: String): ReplayReport {
        val prep = prepare(fixture)
        val index = ExperienceMemoryIndex(buildMemoryRecords(prep.cases))
        val scored = prep.cases.map { pc ->
            val lookup = index.query(
                ExperienceQuery(pc.case.decisionId, pc.direction, pc.case.entryTimeMs, pc.features),
            )
            val action = policy.decide(pc.features, ProviderVotes(pc.case.providers), lookup)
            ReplayMetrics.ScoredCase(pc.case, action, pc.realizedR, pc.features, pc.utcDay, memoryLookup = lookup)
        }
        return report(
            policy.name, prediction, fixture, prep, scored,
            memoryCoverage = ReplayMetrics.memoryCoverage(scored),
            pairedGateApplicable = !policy.reportOnly,
        )
    }

    /**
     * Map scoreable cases to memory records. REFUSES (fail-loud) if any case lacks `exit_time_ms` /
     * `outcome_created_at_ms`: the dual knowledge-time cutoff cannot be enforced without them, and silently
     * dropping such records would bias the memory. Fix = re-export the fixture with the updated SQL.
     */
    private fun buildMemoryRecords(cases: List<PreparedCase>): List<ExperienceRecord> = cases.map { pc ->
        val closedAtMs = pc.case.outcome.exitTimeMs
        val createdAtMs = pc.case.outcome.outcomeCreatedAtMs
        require(closedAtMs != null && createdAtMs != null) {
            "ragmemory requires exit_time_ms AND outcome_created_at_ms on every case, but decision " +
                "'${pc.case.decisionId}' is missing ${missingTimeFields(closedAtMs, createdAtMs)}. " +
                "Re-export the fixture with the updated docs/ops/loop/sql/decision_replay_fixture.sql."
        }
        ExperienceRecord(
            decisionId = pc.case.decisionId,
            direction = pc.direction,
            entryTimeMs = pc.case.entryTimeMs,
            closedAtMs = closedAtMs,
            createdAtMs = createdAtMs,
            features = pc.features,
            realizedR = pc.realizedR,
            pnlPercent = pc.case.outcome.pnlPercent,
            exitReason = pc.case.outcome.exitReason,
        )
    }

    private fun missingTimeFields(closedAtMs: Long?, createdAtMs: Long?): String = listOfNotNull(
        "exit_time_ms".takeIf { closedAtMs == null },
        "outcome_created_at_ms".takeIf { createdAtMs == null },
    ).joinToString(" + ")

    private fun report(
        policyName: String,
        prediction: String,
        fixture: ReplayFixture,
        prep: Prepared,
        scored: List<ReplayMetrics.ScoredCase>,
        memoryCoverage: ReplayMetrics.MemoryCoverage?,
        pairedGateApplicable: Boolean,
    ): ReplayReport = ReplayReport(
        policyName = policyName,
        prediction = prediction,
        schemaVersion = fixture.schemaVersion,
        generatedAtUtc = fixture.generatedAtUtc,
        totalCases = fixture.cases.size,
        excludedMissingCycleId = fixture.excludedMissingCycleId,
        zeroStopUnscoreable = prep.zeroStopUnscoreable,
        badDirection = prep.badDirection,
        missingFeatures = prep.missingFeatures,
        scored = scored,
        result = ReplayMetrics.evaluate(scored),
        memoryCoverage = memoryCoverage,
        pairedGateApplicable = pairedGateApplicable,
    )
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
    val memoryCoverage: ReplayMetrics.MemoryCoverage? = null,
    /** false ⇒ a report-only memory run; the subtractive paired Δnet-R gate section is omitted from the report. */
    val pairedGateApplicable: Boolean = true,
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
        renderMemorySection()
        if (pairedGateApplicable) {
            renderPairedGate(r)
        } else {
            appendLine("## Paired baseline-vs-candidate")
            appendLine("_omitted — report-only run (no vetoes); see the retrieval/calibration block above._")
            appendLine()
        }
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

    /** The subtractive paired Δnet-R gate + veto audit — only for entry filters / ragmemory-veto. */
    private fun StringBuilder.renderPairedGate(r: ReplayMetrics.ReplayResult) {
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
    }

    /** RAG-memory retrieval/calibration block — only for memory runs (report-only; never gates anything). */
    private fun StringBuilder.renderMemorySection() {
        val m = memoryCoverage ?: return
        appendLine("## RAG memory retrieval & calibration (REPORT-ONLY — never gates anything)")
        appendLine("| metric | value |")
        appendLine("|---|---|")
        appendLine("| queries (scoreable cases) | ${m.queries} |")
        appendLine("| coverage % (>=1 eligible neighbor) | ${fmt(m.coveragePct)} |")
        appendLine("| queriesWithAnyNeighbor | ${m.queriesWithAnyNeighbor} |")
        appendLine("| queriesWithMinNeighbors (>=${ReplayMetrics.MIN_NEIGHBORS_FOR_SIGNAL}) | ${m.queriesWithMinNeighbors} |")
        appendLine("| avg neighbors / query | ${fmt(m.avgNeighbors)} |")
        appendLine("| total eligible (summed over queries) | ${m.totalEligible} |")
        appendLine("| excluded: future close | ${m.excludedByFutureClose} |")
        appendLine("| excluded: future created (knowledge-time) | ${m.excludedByFutureCreated} |")
        appendLine("| excluded: <${MemoryFeature.MIN_SHARED_FEATURES}/${MemoryFeature.COUNT} shared features | ${m.excludedTooFewFeatures} |")
        appendLine("| neighbor-avgR↔realizedR sign-agreement % | ${m.signAgreementPct?.let { fmt(it) } ?: "n/a (no covered cases)"} |")
        appendLine("| neighbor-avgR↔realizedR Pearson corr | ${m.neighborRVsRealizedCorr?.let { fmt(it) } ?: "n/a"} |")
        appendLine("| bad-memory-warning rate % | ${fmt(m.badMemoryWarnRatePct)} |")
        appendLine("| calibration gap (conf − neighbor winRate; + = overconfident) | ${m.calibrationGap?.let { fmt(it) } ?: "n/a"} |")
        appendLine()
        appendLine(
            "> Retrieval is report-only at N=31 (thin coverage expected). These measure whether \"similar past " +
                "closed outcomes\" carry a SIGN of predictive/calibration signal — they NEVER authorize a live " +
                "change (promotionEligible/liveEligible stay false). Memory uses a strict DUAL no-lookahead " +
                "cutoff: a neighbor is visible only if BOTH its exchange-close AND its reconciler-record time " +
                "predate the candidate's entry.",
        )
        appendLine()
    }

    private fun feat(s: ReplayMetrics.ScoredCase, k: FeatureKey): String = s.features[k]?.let { fmt(it) } ?: "--"
    private fun fmt(v: Double): String = if (v.isFinite()) String.format("%.3f", v) else "inf"
    private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)
    private fun shortId(id: String): String = if (id.length > 8) id.substring(0, 8) else id
}
