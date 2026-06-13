package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.MarketEvent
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
internal class DecisionReplayRunner(private val klineProvider: KlineProvider) {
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
     * EVAL-ONLY null-baseline HORSE RACE (Increment 1). For each taken trade's entry moment, simulates three
     * arms through the IDENTICAL exit geometry + cost model so only the entry DIRECTION varies:
     *  - A  (champion): the actual committee direction, re-simulated from public klines (NOT Bybit-recorded PnL).
     *  - B0 (random):   a deterministic per-case coin flip (the luck null).
     *  - B1 (trend):    naive 4h-slope follow (the trivial-TA null).
     * Reports per-arm net-R/win%/PF + paired ΔR(A−B0), ΔR(A−B1) via the same UTC-day block bootstrap. The
     * forward path is capped at a FIXED [horizonHours] (NOT A's recorded exit) so A's hold cannot leak into the
     * baselines; entry fill is the first path candle at/after the decision (same convention as ExitRuleBacktestRunner).
     */
    suspend fun runHorseRace(
        fixture: ReplayFixture,
        prediction: String,
        config: AppConfig,
        seed: Long,
        horizonHours: Int,
    ): HorseRaceReport {
        val exit = ExitRuleBacktestRunner(config, klineProvider)
        val horizonMs = horizonHours.toLong() * MS_PER_HOUR
        val atrIntervalMs = (exit.intervalToMinutes(config.exitAtrInterval) ?: 60).toLong() * 60_000L
        val pathIntervalMs = (exit.intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * 60_000L
        val atrLookbackMs = atrIntervalMs * (config.exitAtrPeriod + ATR_LOOKBACK_SLACK)

        var badDirection = 0
        val bySymbol = LinkedHashMap<String, MutableList<HrEntry>>()
        for (case in fixture.cases) {
            val dir = parseDirection(case.direction)
            if (dir == null) {
                badDirection++
                continue
            }
            bySymbol.getOrPut(case.symbol) { ArrayList() }.add(HrEntry(case, dir))
        }

        val aTrades = ArrayList<ReplayMetrics.ArmTrade>()
        val b0Trades = ArrayList<ReplayMetrics.ArmTrade>()
        val b1Trades = ArrayList<ReplayMetrics.ArmTrade>()
        val perCase = ArrayList<HorseRaceCaseRow>()
        var skippedNoPath = 0
        var skippedNoAtr = 0
        var aRecordedNetR = 0.0
        var aRecordedN = 0

        for ((symbol, entries) in bySymbol) {
            if (entries.isEmpty()) continue
            val minEntry = entries.minOf { it.case.entryTimeMs }
            val maxEntry = entries.maxOf { it.case.entryTimeMs }
            val atrCandles = exit.fetchRange(symbol, config.exitAtrInterval, minEntry - atrLookbackMs, maxEntry)
            val pathCandles = exit.fetchRange(symbol, config.exitBacktestPathInterval, minEntry, maxEntry + horizonMs)

            for (e in entries) {
                val case = e.case
                val entryTimeMs = case.entryTimeMs
                val utcDay = entryTimeMs / ReplayMetrics.MS_PER_DAY

                // Entry fill = first path candle at/after the decision (matches ExitRuleBacktestRunner).
                val entryIdx = pathCandles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= entryTimeMs }
                if (entryIdx < 0) {
                    skippedNoPath++
                    continue
                }
                val entryPrice = pathCandles[entryIdx].open
                if (entryPrice <= 0.0) {
                    skippedNoPath++
                    continue
                }
                // Forward path capped at the FIXED horizon (NOT A's recorded exit) — identical for all arms.
                // Cap by candle CLOSE (start + interval), not start: a candle that opens before the horizon but
                // closes after it must NOT contribute a TP/SL touch — that would leak post-horizon price action
                // into every arm. Excluding it ⇒ the trade marks unresolved at the fixed horizon.
                val horizonEnd = entryTimeMs + horizonMs
                val path = pathCandles.subList(entryIdx, pathCandles.size)
                    .takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= horizonEnd }
                if (path.isEmpty()) {
                    skippedNoPath++
                    continue
                }
                // Pre-entry ATR candles (closed by entry). ATR availability is direction-independent: probe
                // once and, if unavailable, skip the entry for ALL arms so the arms stay paired.
                val preEntry = atrCandles.filter { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= entryTimeMs }
                if (exit.atrPlanFor(e.direction, entryPrice, preEntry) == null) {
                    skippedNoAtr++
                    continue
                }

                val slope = featureSvc
                    .reconstruct(symbol, entryTimeMs, e.direction, case.consensusScore, ProviderVotes(case.providers))[FeatureKey.TREND_SLOPE_PCT_4H]
                val b0Dir = HorseRaceArms.randomDirection(seed, case.decisionId, symbol, entryTimeMs)
                val b1Dir = HorseRaceArms.trendDirection(slope)

                val a = simulateArm(exit, case, symbol, utcDay, e.direction, entryPrice, preEntry, path)
                val b0 = simulateArm(exit, case, symbol, utcDay, b0Dir, entryPrice, preEntry, path)
                val b1 = if (b1Dir == null) {
                    ReplayMetrics.ArmTrade(
                        case.decisionId, symbol, utcDay,
                        direction = null, r = null, netPnlPct = null, win = false, unresolved = false, skippedReason = "no-slope",
                    )
                } else {
                    simulateArm(exit, case, symbol, utcDay, b1Dir, entryPrice, preEntry, path)
                }
                aTrades += a
                b0Trades += b0
                b1Trades += b1

                // A-sim vs A-recorded parity: recorded R uses the fixture's OWN stop geometry + recorded pnl%.
                val recRiskPct = abs(case.entryPrice - case.stopLossPrice) / case.entryPrice * 100.0
                if (recRiskPct > 0.0) {
                    aRecordedNetR += case.outcome.pnlPercent / recRiskPct
                    aRecordedN++
                }
                perCase += HorseRaceCaseRow(case.decisionId, symbol, utcDay, e.direction.name, a.r, b0Dir.name, b0.r, b1Dir?.name, b1.r)
            }
        }

        val summaries = listOf(
            ReplayMetrics.summarizeArm(HorseRaceArm.A_AI.armName, aTrades),
            ReplayMetrics.summarizeArm(HorseRaceArm.B0_RANDOM.armName, b0Trades),
            ReplayMetrics.summarizeArm(HorseRaceArm.B1_TREND.armName, b1Trades),
        )
        val pairedDeltas = listOf(
            ReplayMetrics.pairedArmDelta(HorseRaceArm.A_AI.armName, HorseRaceArm.B0_RANDOM.armName, aTrades, b0Trades),
            ReplayMetrics.pairedArmDelta(HorseRaceArm.A_AI.armName, HorseRaceArm.B1_TREND.armName, aTrades, b1Trades),
        )
        return HorseRaceReport(
            prediction = prediction,
            schemaVersion = fixture.schemaVersion,
            generatedAtUtc = fixture.generatedAtUtc,
            totalCases = fixture.cases.size,
            badDirection = badDirection,
            skippedNoPath = skippedNoPath,
            skippedNoAtr = skippedNoAtr,
            seed = seed,
            horizonHours = horizonHours,
            atrInterval = config.exitAtrInterval,
            pathInterval = config.exitBacktestPathInterval,
            feeBps = config.exitBacktestFeeBps,
            slippageBps = config.exitBacktestSlippageBps,
            summaries = summaries,
            pairedDeltas = pairedDeltas,
            aSimNetR = summaries.first().netR,
            aRecordedNetR = aRecordedNetR,
            aRecordedN = aRecordedN,
            perCase = perCase,
        )
    }

    /** Simulate ONE arm at one entry through the shared ATR exit + cost model (SL_FIRST tie-break). */
    private fun simulateArm(
        exit: ExitRuleBacktestRunner,
        case: ReplayCase,
        symbol: String,
        utcDay: Long,
        direction: SignalDirection,
        entryPrice: Double,
        preEntry: List<MarketEvent.CandleUpdate>,
        path: List<MarketEvent.CandleUpdate>,
    ): ReplayMetrics.ArmTrade {
        // Identical exit geometry for every arm: ATR plan (probed available upstream); fixed is a never-reached
        // safety net. SL_FIRST is the pessimistic tie-break, applied equally to all arms.
        val plan = exit.atrPlanFor(direction, entryPrice, preEntry) ?: exit.fixedPlanFor(direction, entryPrice)
        val touch = exit.simulate(direction, entryPrice, plan, path)
        val rt = exit.perTrade(direction, entryPrice, plan, touch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
        return ReplayMetrics.ArmTrade(
            decisionId = case.decisionId,
            symbol = symbol,
            utcDay = utcDay,
            direction = direction.name,
            r = rt.rMultiple,
            netPnlPct = rt.netPnlPct,
            win = rt.netPnlPct > 0.0,
            unresolved = rt.unresolved,
            skippedReason = null,
        )
    }

    private fun parseDirection(s: String): SignalDirection? = when (s.uppercase()) {
        "LONG" -> SignalDirection.LONG
        "SHORT" -> SignalDirection.SHORT
        else -> null
    }

    private data class HrEntry(val case: ReplayCase, val direction: SignalDirection)

    private companion object {
        const val MS_PER_HOUR = 3_600_000L
        const val ATR_LOOKBACK_SLACK = 5 // extra ATR candles beyond period+1 to absorb gaps/unconfirmed edges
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

/** One entry's per-arm directions + realized R (for the audit table). An R of null = unscoreable for that arm. */
internal data class HorseRaceCaseRow(
    val decisionId: String,
    val symbol: String,
    val utcDay: Long,
    val aDir: String,
    val aR: Double?,
    val b0Dir: String,
    val b0R: Double?,
    val b1Dir: String?,
    val b1R: Double?,
)

/** Rendered, auditable result of one EVAL-ONLY horse-race run. */
internal data class HorseRaceReport(
    val prediction: String,
    val schemaVersion: Int,
    val generatedAtUtc: String,
    val totalCases: Int,
    val badDirection: Int,
    val skippedNoPath: Int,
    val skippedNoAtr: Int,
    val seed: Long,
    val horizonHours: Int,
    val atrInterval: String,
    val pathInterval: String,
    val feeBps: Double,
    val slippageBps: Double,
    val summaries: List<ReplayMetrics.ArmSummary>,
    val pairedDeltas: List<ReplayMetrics.PairedDelta>,
    val aSimNetR: Double,
    val aRecordedNetR: Double,
    val aRecordedN: Int,
    val perCase: List<HorseRaceCaseRow>,
    // Eval-only: a horse race can NEVER authorize a live/promotion change, regardless of the numbers.
    val promotionEligible: Boolean = false,
    val liveEligible: Boolean = false,
) {
    fun render(): String = buildString {
        appendLine("# Offline Decision-Replay HORSE RACE (EVAL-ONLY) — A(ai) vs B0(random) vs B1(trend)")
        appendLine()
        appendLine("- prediction (pre-registered): $prediction")
        appendLine("- fixture: schema v$schemaVersion, generated $generatedAtUtc, $totalCases cases")
        appendLine("- entries: same taken-trade timestamps for all arms; ALL arms simulated through the same ATR exit + cost model")
        appendLine("- forward horizon: ${horizonHours}h (FIXED — not A's recorded exit; equal for all arms)")
        appendLine("- exit/cost: tieBreak=SL_FIRST, path=$pathInterval, atr=$atrInterval, fees=${feeBps}bps, slip=${slippageBps}bps")
        appendLine("- B0 seed: $seed (deterministic, order-independent)")
        appendLine("- skipped: bad-direction=$badDirection, no-path=$skippedNoPath, no-ATR(all arms)=$skippedNoAtr")
        appendLine()
        appendLine("## Per-arm summary")
        appendLine("| arm | scoreableN | skipped | win% | netR | avgR | PF | unresolved |")
        appendLine("|---|---|---|---|---|---|---|---|")
        for (s in summaries) {
            appendLine(
                "| ${s.armName} | ${s.scoreableN} | ${s.skippedN} | ${fmt(s.winRatePct)} | ${fmt(s.netR)} | " +
                    "${fmt(s.avgR)} | ${pf(s.pf)} | ${s.unresolvedN} |",
            )
        }
        appendLine()
        appendLine("## Paired arm deltas (champion − baseline; UTC-day block bootstrap, seed ${ReplayMetrics.BOOTSTRAP_SEED})")
        appendLine("| comparison | commonN | uniqueDays | lowBlockN | meanDeltaR | deltaR 95% LB |")
        appendLine("|---|---|---|---|---|---|")
        for (d in pairedDeltas) {
            appendLine(
                "| ${d.armName} - ${d.vsArmName} | ${d.commonN} | ${d.uniqueUtcDays} | ${d.lowBlockN} | " +
                    "${fmt(d.meanDeltaR)} | ${fmt(d.ciLowerBound)} |",
            )
        }
        appendLine()
        appendLine("## A parity (simulated vs recorded)")
        appendLine("- A simulated net-R: ${fmt(aSimNetR)}")
        appendLine("- A recorded net-R (fixture pnl%/stop, N=$aRecordedN): ${fmt(aRecordedNetR)}")
        appendLine(
            "- diff (sim − recorded): ${fmt(aSimNetR - aRecordedNetR)} — expected small; a large gap ⇒ " +
                "geometry/horizon mismatch worth investigating (recorded uses live exits + full hold; sim uses ATR + ${horizonHours}h).",
        )
        appendLine()
        appendLine("| promotionEligible | $promotionEligible |")
        appendLine("| liveEligible | $liveEligible |")
        appendLine(
            "> EVAL-ONLY: this is an entry-DIRECTION horse race with identical exits/costs — NOT a portfolio " +
                "simulator (no RiskManager lifecycle, cooldowns, or anti-whipsaw state) and underpowered at small " +
                "N (a SIGN test, not proof). It NEVER authorizes a live change.",
        )
        appendLine()
        appendLine("## Per-case directions & R (A | B0 | B1)")
        appendLine("| decision | symbol | A dir | A R | B0 dir | B0 R | B1 dir | B1 R |")
        appendLine("|---|---|---|---|---|---|---|---|")
        for (c in perCase.sortedWith(compareBy({ it.utcDay }, { it.decisionId }))) {
            appendLine(
                "| ${shortId(c.decisionId)} | ${c.symbol} | ${c.aDir} | ${optR(c.aR)} | ${c.b0Dir} | ${optR(c.b0R)} | " +
                    "${c.b1Dir ?: "--"} | ${optR(c.b1R)} |",
            )
        }
    }

    private fun optR(v: Double?): String = v?.let { fmt(it) } ?: "--"
    private fun fmt(v: Double): String = if (v.isFinite()) String.format("%.3f", v) else "inf"
    private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)
    private fun shortId(id: String): String = if (id.length > 8) id.substring(0, 8) else id
}
