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

                val a = simulateArm(exit, case.decisionId, symbol, utcDay, e.direction, entryPrice, preEntry, path)
                val b0 = simulateArm(exit, case.decisionId, symbol, utcDay, b0Dir, entryPrice, preEntry, path)
                val b1 = if (b1Dir == null) {
                    ReplayMetrics.ArmTrade(
                        case.decisionId, symbol, utcDay,
                        direction = null, r = null, netPnlPct = null, win = false, unresolved = false, skippedReason = "no-slope",
                    )
                } else {
                    simulateArm(exit, case.decisionId, symbol, utcDay, b1Dir, entryPrice, preEntry, path)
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

    /**
     * EVAL-ONLY value-of-restraint measure (Increment 2). Re-simulates the REJECTED directional decisions
     * (`non_actions`) the gate declined, through the SAME ATR exit + cost model + fixed [horizonHours] the horse
     * race uses, to estimate the policy delta ΔR(P_all − P_gate) = Σ simulated R over the rejected set (taken
     * trades are common to both policies, so they cancel). NEGATIVE ⇒ the gate avoided losses (adds value);
     * POSITIVE ⇒ it left money on the table. Default [scope] = gate-only (the conviction gate); all-directional
     * is a looser diagnostic. Fresh re-sim — the recorded `hypothetical_outcome_percent` is parity-only. Entry
     * fill = first path candle at/after the decision (same convention as the horse race). Rows whose forward
     * klines do not cover the full fixed horizon are SKIPPED as immature (never scored on a truncated window).
     */
    suspend fun runRestraint(
        fixture: ReplayFixture,
        prediction: String,
        config: AppConfig,
        seed: Long,
        horizonHours: Int,
        scope: RestraintScope,
    ): RestraintReport {
        require(fixture.nonActions.isNotEmpty()) {
            "restraint mode needs a non_actions section in the fixture, but it is empty. Re-export with the " +
                "updated docs/ops/loop/sql/decision_replay_fixture.sql (scripts/export-decision-replay-fixture.sh)."
        }
        val exit = ExitRuleBacktestRunner(config, klineProvider)
        val horizonMs = horizonHours.toLong() * MS_PER_HOUR
        val atrIntervalMs = (exit.intervalToMinutes(config.exitAtrInterval) ?: 60).toLong() * 60_000L
        val pathIntervalMs = (exit.intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * 60_000L
        val atrLookbackMs = atrIntervalMs * (config.exitAtrPeriod + ATR_LOOKBACK_SLACK)

        // Reason-class breakdown over the WHOLE exported non_actions set (honesty: shows composition).
        val classCounts = LinkedHashMap<String, Int>()
        for (na in fixture.nonActions) {
            val label = RejectionReasons.classify(na.rejectionReason).label
            classCounts[label] = (classCounts[label] ?: 0) + 1
        }

        var outOfScope = 0
        var badDirection = 0
        var nonPositiveEntry = 0
        val bySymbol = LinkedHashMap<String, MutableList<RestraintEntry>>()
        for (na in fixture.nonActions) {
            if (!RejectionReasons.inScope(RejectionReasons.classify(na.rejectionReason), scope)) {
                outOfScope++
                continue
            }
            val dir = parseDirection(na.consideredDirection)
            if (dir == null) {
                badDirection++
                continue
            }
            if (na.hypotheticalEntryPrice <= 0.0) {
                nonPositiveEntry++
                continue
            }
            bySymbol.getOrPut(na.symbol) { ArrayList() }.add(RestraintEntry(na, dir))
        }
        val inScopeN = bySymbol.values.sumOf { it.size }

        val trades = ArrayList<ReplayMetrics.ArmTrade>()
        val rows = ArrayList<RestraintCaseRow>()
        var skippedNoPath = 0
        var skippedNoAtr = 0
        var skippedImmature = 0
        var driftSumAbs = 0.0
        var driftN = 0

        for ((symbol, entries) in bySymbol) {
            if (entries.isEmpty()) continue
            val minEntry = entries.minOf { it.na.entryTimeMs }
            val maxEntry = entries.maxOf { it.na.entryTimeMs }
            val atrCandles = exit.fetchRange(symbol, config.exitAtrInterval, minEntry - atrLookbackMs, maxEntry)
            val pathCandles = exit.fetchRange(symbol, config.exitBacktestPathInterval, minEntry, maxEntry + horizonMs)
            // Data frontier = CLOSE time of the latest fetched path candle. An entry whose horizon extends past
            // this is IMMATURE (public klines don't yet cover the full window) ⇒ skipped (no truncated scoring).
            val dataFrontierMs = pathCandles.lastOrNull()?.let { it.timestamp.toEpochMilliseconds() + pathIntervalMs }

            for (e in entries) {
                val na = e.na
                val entryTimeMs = na.entryTimeMs
                val utcDay = entryTimeMs / ReplayMetrics.MS_PER_DAY
                val horizonEnd = entryTimeMs + horizonMs

                // Maturity: the full [entry, entry+horizon] window must be covered by available klines.
                if (dataFrontierMs == null || dataFrontierMs < horizonEnd) {
                    skippedImmature++
                    continue
                }
                // Entry fill = first path candle at/after the decision (matches the horse race + ExitRuleBacktestRunner).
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
                // Forward path capped at the FIXED horizon by candle CLOSE (no post-horizon leak), same as the horse race.
                val path = pathCandles.subList(entryIdx, pathCandles.size)
                    .takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= horizonEnd }
                if (path.isEmpty()) {
                    skippedNoPath++
                    continue
                }
                val preEntry = atrCandles.filter { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= entryTimeMs }
                // ATR probe + SKIP (NO fixed fallback) — aligned with runHorseRace + NonActionScoringWorker.
                if (exit.atrPlanFor(e.direction, entryPrice, preEntry) == null) {
                    skippedNoAtr++
                    continue
                }
                val t = simulateArm(exit, na.nonActionId, symbol, utcDay, e.direction, entryPrice, preEntry, path)
                trades += t
                driftSumAbs += abs(entryPrice - na.hypotheticalEntryPrice) / na.hypotheticalEntryPrice * 100.0
                driftN++
                rows += RestraintCaseRow(
                    nonActionId = na.nonActionId,
                    symbol = symbol,
                    utcDay = utcDay,
                    direction = e.direction.name,
                    reasonClass = RejectionReasons.classify(na.rejectionReason).label,
                    signalConfidence = na.signalConfidence,
                    r = t.r,
                    netPnlPct = t.netPnlPct,
                    recordedOutcomePct = na.hypotheticalOutcomePercent,
                )
            }
        }

        val summary = ReplayMetrics.summarizeArm(B2_ARM_NAME, trades)
        val scoreable = trades.filter { it.r != null }
        val dayRs = scoreable.map { it.utcDay to (it.r ?: 0.0) }
        val meanCi = ReplayMetrics.restraintMeanCi(dayRs, seed)

        // Day-sum policy total over the FULL considered-day universe = taken-trade days ∪ ALL in-scope rejected
        // days (incl. days whose only in-scope row was SKIPPED immature/no-ATR/no-path ⇒ they contribute 0), so
        // the period total ΔR isn't conditional on the scoreable rejected days (Codex P0).
        val takenDays = fixture.cases.map { it.entryTimeMs / ReplayMetrics.MS_PER_DAY }
        val inScopeRejectedDays = bySymbol.values.flatten().map { it.na.entryTimeMs / ReplayMetrics.MS_PER_DAY }
        val rejectedRByDay = dayRs.groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
        val consideredDays = (takenDays + inScopeRejectedDays).toSet().sorted()
        val totalCi = ReplayMetrics.restraintDaySumCi(consideredDays, rejectedRByDay, seed)

        return RestraintReport(
            prediction = prediction,
            scope = scope,
            schemaVersion = fixture.schemaVersion,
            generatedAtUtc = fixture.generatedAtUtc,
            fixtureNonActions = fixture.nonActions.size,
            nonActionsTotal = fixture.nonActionsTotal,
            excludedNeutralOrNoEntry = fixture.excludedNonActionsNeutralOrNoEntry,
            reasonClassCounts = classCounts,
            outOfScope = outOfScope,
            inScopeN = inScopeN,
            badDirection = badDirection,
            nonPositiveEntry = nonPositiveEntry,
            skippedImmature = skippedImmature,
            skippedNoPath = skippedNoPath,
            skippedNoAtr = skippedNoAtr,
            seed = seed,
            horizonHours = horizonHours,
            atrInterval = config.exitAtrInterval,
            pathInterval = config.exitBacktestPathInterval,
            feeBps = config.exitBacktestFeeBps,
            slippageBps = config.exitBacktestSlippageBps,
            summary = summary,
            meanCi = meanCi,
            totalCi = totalCi,
            consideredDays = consideredDays.size,
            rejectionActiveDays = rejectedRByDay.keys.size,
            avgEntryDriftPct = if (driftN > 0) driftSumAbs / driftN else null,
            rows = rows,
        )
    }

    /**
     * EVAL-ONLY CANDIDATE-SET backtest (Loop 36). Over the FULL actionable committee decision space (taken ∪
     * rejected ∪ would-be cycles), simulates BOTH LONG and SHORT outcomes ONCE per point through the SAME ATR
     * exit + cost model the horse race uses, then scores several decision strategies (consensus-gate, always-
     * trade, trend-only, per-provider, random, no-action) over the shared scoreable set and reports the two
     * decision-relevant paired contrasts: RESTRAINT (consensus − always-trade) and SELECTION (consensus − trend).
     *
     * Population = candidate_points that pass the LIVE pre-direction gates ([CandidateGate.majorityDirection]:
     * ≥2 resolved providers + non-tied majority). The consensus-ratio + agreeing-confidence thresholds are
     * STRATEGY gates ([CandidateGate.consensusVote]), not population gates. A point is scoreable iff a valid
     * entry exists AND ATR is available for BOTH directions AND the forward horizon is fully matured — otherwise
     * it is dropped from ALL strategies (single shared denominator ⇒ honest paired bootstrap). ReversalGuard /
     * open-position state is OUT OF SCOPE (a conviction-gate reconstruction, not a full live-trading replay).
     */
    suspend fun runCandidateSet(
        fixture: ReplayFixture,
        prediction: String,
        config: AppConfig,
        seed: Long,
        horizonHours: Int,
        consensusRatioThreshold: Double,
        confThreshold: Double,
    ): CandidateSetReport {
        require(fixture.candidatePoints.isNotEmpty()) {
            "candidate-set mode needs a candidate_points section in the fixture, but it is empty. Re-export with " +
                "the updated docs/ops/loop/sql/decision_replay_fixture.sql (scripts/export-decision-replay-fixture.sh)."
        }
        val exit = ExitRuleBacktestRunner(config, klineProvider)
        val horizonMs = horizonHours.toLong() * MS_PER_HOUR
        val atrIntervalMs = (exit.intervalToMinutes(config.exitAtrInterval) ?: 60).toLong() * 60_000L
        val pathIntervalMs = (exit.intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * 60_000L
        val atrLookbackMs = atrIntervalMs * (config.exitAtrPeriod + ATR_LOOKBACK_SLACK)

        // --- Resolve votes + apply the LIVE population gates (>=2 resolved providers + non-tied majority). ---
        var excludedInsufficientProviders = 0
        var excludedNeutralOrTied = 0
        var actionableMatchedTaken = 0
        val bySymbol = LinkedHashMap<String, MutableList<CandEntry>>()
        for (cp in fixture.candidatePoints) {
            val votes = CandidateGate.resolveAll(cp)
            val majority = CandidateGate.majorityDirection(votes)
            if (majority == null) {
                if (votes.count { it.direction != null } < CandidateGate.MIN_PROVIDERS) {
                    excludedInsufficientProviders++
                } else {
                    excludedNeutralOrTied++
                }
                continue
            }
            if (cp.hasTaken) actionableMatchedTaken++
            bySymbol.getOrPut(cp.symbol) { ArrayList() }.add(CandEntry(cp, votes, majority))
        }
        val actionableN = bySymbol.values.sumOf { it.size }

        // --- Rejected reconciliation: EXACT by cycle_id when the non_action carries it (v2 rows),
        // HEURISTIC nearest-timestamp ONLY for historical null-cycle rows (Codex code review P0:
        // multiple nearby same-symbol evaluations must not be matched to the wrong point).
        // Reports matched / ambiguous / unmatched / maxLag so fixture drift is DETECTABLE. ---
        val notTakenTsBySymbol: Map<String, List<Long>> = bySymbol.mapValues { (_, entries) ->
            entries.filter { !it.point.hasTaken }.map { it.point.decisionTsMs }.sorted()
        }
        val notTakenCycleKeys: Set<Pair<String, String>> = bySymbol.values.asSequence().flatten()
            .filter { !it.point.hasTaken }
            .map { it.point.cycleId to it.point.symbol }
            .toSet()
        var rejectedExactMatched = 0
        var rejectedHeuristicMatched = 0
        var rejectedAmbiguous = 0
        var rejectedUnmatched = 0
        var rejectedMaxLagMs = 0L
        val directionalNonActions = fixture.nonActions.filter { parseDirection(it.consideredDirection) != null }
        for (na in directionalNonActions) {
            val naCycleId = na.cycleId
            if (naCycleId != null) {
                // v2 row: exact-or-unmatched. A cycle-stamped row never falls back to the
                // heuristic — a miss here is a real drift signal, not a matching artifact.
                if ((naCycleId to na.symbol) in notTakenCycleKeys) rejectedExactMatched++ else rejectedUnmatched++
                continue
            }
            val within = notTakenTsBySymbol[na.symbol].orEmpty().filter { abs(it - na.entryTimeMs) <= REJECTED_MATCH_WINDOW_MS }
            when {
                within.isEmpty() -> rejectedUnmatched++
                within.size > 1 -> rejectedAmbiguous++
                else -> {
                    rejectedHeuristicMatched++
                    rejectedMaxLagMs = maxOf(rejectedMaxLagMs, abs(within.single() - na.entryTimeMs))
                }
            }
        }

        // --- Simulate BOTH directions ONCE per actionable point; uniform scoreable-set (drop from ALL strategies). ---
        val points = ArrayList<CandScoredPoint>()
        var skippedNoPath = 0
        var skippedNoAtr = 0
        var skippedImmature = 0
        var skippedZeroStop = 0
        for ((symbol, entries) in bySymbol) {
            if (entries.isEmpty()) continue
            val minEntry = entries.minOf { it.point.decisionTsMs }
            val maxEntry = entries.maxOf { it.point.decisionTsMs }
            val atrCandles = exit.fetchRange(symbol, config.exitAtrInterval, minEntry - atrLookbackMs, maxEntry)
            val pathCandles = exit.fetchRange(symbol, config.exitBacktestPathInterval, minEntry, maxEntry + horizonMs)
            val dataFrontierMs = pathCandles.lastOrNull()?.let { it.timestamp.toEpochMilliseconds() + pathIntervalMs }

            for (e in entries) {
                val ts = e.point.decisionTsMs
                val utcDay = ts / ReplayMetrics.MS_PER_DAY
                val horizonEnd = ts + horizonMs
                // Maturity: the full [entry, entry+horizon] window must be covered by available klines.
                if (dataFrontierMs == null || dataFrontierMs < horizonEnd) {
                    skippedImmature++
                    continue
                }
                val entryIdx = pathCandles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= ts }
                if (entryIdx < 0) {
                    skippedNoPath++
                    continue
                }
                val entryPrice = pathCandles[entryIdx].open
                if (entryPrice <= 0.0) {
                    skippedNoPath++
                    continue
                }
                val path = pathCandles.subList(entryIdx, pathCandles.size)
                    .takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= horizonEnd }
                if (path.isEmpty()) {
                    skippedNoPath++
                    continue
                }
                val preEntry = atrCandles.filter { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= ts }
                // ATR probe for BOTH directions (Codex P0): a point unscoreable for EITHER side is dropped for ALL
                // strategies — never reach simulateArm's fixedPlanFor fallback (it would manufacture a non-null R).
                if (exit.atrPlanFor(SignalDirection.LONG, entryPrice, preEntry) == null ||
                    exit.atrPlanFor(SignalDirection.SHORT, entryPrice, preEntry) == null
                ) {
                    skippedNoAtr++
                    continue
                }
                val longT = simulateArm(exit, e.point.pointId, symbol, utcDay, SignalDirection.LONG, entryPrice, preEntry, path)
                val shortT = simulateArm(exit, e.point.pointId, symbol, utcDay, SignalDirection.SHORT, entryPrice, preEntry, path)
                // Zero/invalid stop ⇒ null R ⇒ unscoreable; drop the point UNIFORMLY (both sides, all strategies).
                val rLong = longT.r
                val rShort = shortT.r
                if (rLong == null || rShort == null) {
                    skippedZeroStop++
                    continue
                }
                points += CandScoredPoint(
                    pointId = e.point.pointId,
                    symbol = symbol,
                    utcDay = utcDay,
                    decisionTsMs = ts,
                    votes = e.votes,
                    majority = e.majority,
                    rLong = rLong,
                    rShort = rShort,
                    netLong = longT.netPnlPct ?: 0.0,
                    netShort = shortT.netPnlPct ?: 0.0,
                    unresolvedLong = longT.unresolved,
                    unresolvedShort = shortT.unresolved,
                    slope4h = featureSvc.trendSlope4h(symbol, ts),
                )
            }
        }

        // --- Build strategy picks over the shared scoreable set (NoAction / NEUTRAL ⇒ 0R scored point). ---
        fun pick(p: CandScoredPoint, dir: SignalDirection?): ReplayMetrics.StrategyPick = when (dir) {
            SignalDirection.LONG ->
                ReplayMetrics.StrategyPick(p.pointId, p.symbol, p.utcDay, "LONG", p.rLong, p.netLong, p.unresolvedLong)
            SignalDirection.SHORT ->
                ReplayMetrics.StrategyPick(p.pointId, p.symbol, p.utcDay, "SHORT", p.rShort, p.netShort, p.unresolvedShort)
            else -> ReplayMetrics.StrategyPick(p.pointId, p.symbol, p.utcDay, null, 0.0, 0.0, unresolved = false)
        }

        val consensusPicks = points.map { pick(it, CandidateGate.consensusVote(it.votes, consensusRatioThreshold, confThreshold)) }
        val alwaysPicks = points.map { pick(it, it.majority) }
        val trendPicks = points.map { pick(it, HorseRaceArms.trendDirection(it.slope4h)) }
        val randomPicks = points.map { pick(it, HorseRaceArms.randomDirection(seed, it.pointId, it.symbol, it.decisionTsMs)) }
        val noActionPicks = points.map { pick(it, null) }
        val providerNames = points.flatMap { p -> p.votes.map { it.provider } }.distinct().sorted()
        val perProviderPicks = providerNames.associateWith { name ->
            points.map { p -> pick(p, p.votes.firstOrNull { it.provider == name }?.direction) }
        }

        val summaries = buildList {
            add(ReplayMetrics.summarizeStrategy(CONSENSUS_GATE, consensusPicks))
            add(ReplayMetrics.summarizeStrategy(ALWAYS_TRADE, alwaysPicks))
            add(ReplayMetrics.summarizeStrategy(TREND_ONLY, trendPicks))
            for (name in providerNames) add(ReplayMetrics.summarizeStrategy("provider:$name", perProviderPicks.getValue(name)))
            add(ReplayMetrics.summarizeStrategy(RANDOM, randomPicks))
            add(ReplayMetrics.summarizeStrategy(NOACTION_FLOOR, noActionPicks))
        }
        // RESTRAINT = consensus − always-trade (does abstaining help?). SELECTION = consensus − trend-only.
        val restraintDelta = ReplayMetrics.strategyPairedDelta(CONSENSUS_GATE, ALWAYS_TRADE, consensusPicks, alwaysPicks)
        val selectionDelta = ReplayMetrics.strategyPairedDelta(CONSENSUS_GATE, TREND_ONLY, consensusPicks, trendPicks)

        return CandidateSetReport(
            prediction = prediction,
            schemaVersion = fixture.schemaVersion,
            generatedAtUtc = fixture.generatedAtUtc,
            candidatePointsTotal = fixture.candidatePoints.size,
            actionableN = actionableN,
            excludedInsufficientProviders = excludedInsufficientProviders,
            excludedNeutralOrTied = excludedNeutralOrTied,
            actionableMatchedTaken = actionableMatchedTaken,
            fixtureTakenCases = fixture.cases.size,
            fixtureRejectedNonActions = fixture.nonActions.size,
            directionalNonActionsN = directionalNonActions.size,
            rejectedExactMatched = rejectedExactMatched,
            rejectedHeuristicMatched = rejectedHeuristicMatched,
            rejectedAmbiguous = rejectedAmbiguous,
            rejectedUnmatched = rejectedUnmatched,
            rejectedMaxLagMs = rejectedMaxLagMs,
            scoreableN = points.size,
            skippedImmature = skippedImmature,
            skippedNoPath = skippedNoPath,
            skippedNoAtr = skippedNoAtr,
            skippedZeroStop = skippedZeroStop,
            seed = seed,
            horizonHours = horizonHours,
            consensusRatioThreshold = consensusRatioThreshold,
            confThreshold = confThreshold,
            configMinAvgConfidence = config.minAverageConfidence,
            atrInterval = config.exitAtrInterval,
            pathInterval = config.exitBacktestPathInterval,
            feeBps = config.exitBacktestFeeBps,
            slippageBps = config.exitBacktestSlippageBps,
            summaries = summaries,
            restraintDelta = restraintDelta,
            selectionDelta = selectionDelta,
        )
    }

    /**
     * Simulate ONE arm at one entry through the shared ATR exit + cost model (SL_FIRST tie-break). Generic in
     * [entryId] (decision_id for the horse race, non_action_id for restraint) so both run paths reuse it. ATR
     * availability is probed by the CALLER, which SKIPS the entry when unavailable; the [fixedPlanFor] here is a
     * never-reached safety net, never a silent fallback.
     */
    private fun simulateArm(
        exit: ExitRuleBacktestRunner,
        entryId: String,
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
            decisionId = entryId,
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

    private data class RestraintEntry(val na: ReplayNonAction, val direction: SignalDirection)

    /** An actionable candidate point + its resolved provider votes + the (non-null) population-majority direction. */
    private data class CandEntry(
        val point: ReplayCandidatePoint,
        val votes: List<CandidateGate.ProviderVote>,
        val majority: SignalDirection,
    )

    /** A candidate point with BOTH directions pre-simulated once (the shared input every strategy selects over). */
    private data class CandScoredPoint(
        val pointId: String,
        val symbol: String,
        val utcDay: Long,
        val decisionTsMs: Long,
        val votes: List<CandidateGate.ProviderVote>,
        val majority: SignalDirection,
        val rLong: Double,
        val rShort: Double,
        val netLong: Double,
        val netShort: Double,
        val unresolvedLong: Boolean,
        val unresolvedShort: Boolean,
        val slope4h: Double?,
    )

    private companion object {
        const val MS_PER_HOUR = 3_600_000L
        const val ATR_LOOKBACK_SLACK = 5 // extra ATR candles beyond period+1 to absorb gaps/unconfirmed edges
        const val B2_ARM_NAME = "B2-always-trade"

        // Candidate-set strategy names (Loop 36).
        const val CONSENSUS_GATE = "consensus-gate"
        const val ALWAYS_TRADE = "always-trade"
        const val TREND_ONLY = "trend-only"
        const val RANDOM = "random"
        const val NOACTION_FLOOR = "noaction-floor"

        // Heuristic window for matching a rejected non_action (no cycle_id) to an actionable-not-taken point.
        const val REJECTED_MATCH_WINDOW_MS = 600_000L // 10 min — non_action ts ≈ the cycle decision ts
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
        renderTrendAlignCaveat()
        renderMemorySection()
        if (pairedGateApplicable) {
            renderPairedGate(r)
        } else {
            appendLine("## Paired baseline-vs-candidate")
            appendLine("_omitted — report-only run (no vetoes); see the retrieval/calibration block above._")
            appendLine()
        }
        appendLine("## Per-case features (entry-time; CI/ER reconstructed lookahead-safe)")
        appendLine("| decision | symbol | dir | result | realized R | CI_1h | ER_1h | CI_4h | ER_4h | slope4h | action |")
        appendLine("|---|---|---|---|---|---|---|---|---|---|---|")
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
                    "${feat(s, FeatureKey.CI_4H)} | ${feat(s, FeatureKey.ER_4H)} | ${feat(s, FeatureKey.TREND_SLOPE_PCT_4H)} | $act |",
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
        val audit = ReplayMetrics.dropAudit(scored)
        appendLine(
            "## Veto audit (${vetoed.size} removed: ${audit.droppedWinners} winners / ${audit.droppedLosers} losers; " +
                "each was a TAKEN trade scored as 0R)",
        )
        val byDir = ReplayMetrics.dropAuditByDirection(scored)
        appendLine(
            "- by direction: LONG dropped ${byDir.longDroppedWinners}W/${byDir.longDroppedLosers}L " +
                "(${byDir.longTotal}) · SHORT dropped ${byDir.shortDroppedWinners}W/${byDir.shortDroppedLosers}L " +
                "(${byDir.shortTotal})",
        )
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

    /**
     * PERSISTED caveat for `trend-align` runs (Loop 34) — written into report.md itself (the stdout echo in
     * DecisionReplayMain is NOT persisted). Keyed narrowly on the policy name so other filters are unaffected.
     */
    private fun StringBuilder.renderTrendAlignCaveat() {
        if (!policyName.startsWith("trend-align")) return
        appendLine(
            "> ⚠️ CAVEAT (trend-align, eval-only): this filter captures largely the SAME beta as the horse-race " +
                "B1 arm (naive 4h-trend). The slope is entry-time / lookahead-safe (NOT leakage), but a strong " +
                "in-sample fit on ONE regime is SIGN-not-proof. Do NOT advance to a live shadow on this result " +
                "alone — it must first clear a GENERALIZATION check (chronological first-half/second-half split " +
                "AND a fresh later/opposite-regime fixture, each with LB>0). promotion/liveEligible stay false.",
        )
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

/** One rejected decision re-simulated (audit table). [r]/[netPnlPct] null only if unscoreable; recorded = diagnostic. */
internal data class RestraintCaseRow(
    val nonActionId: String,
    val symbol: String,
    val utcDay: Long,
    val direction: String,
    val reasonClass: String,
    /** Nullable since v2 — trend-sourced rejections carry no AI confidence. */
    val signalConfidence: Double?,
    val r: Double?,
    val netPnlPct: Double?,
    val recordedOutcomePct: Double?,
)

/** Rendered, auditable result of one EVAL-ONLY value-of-restraint run (Increment 2). */
internal data class RestraintReport(
    val prediction: String,
    val scope: RestraintScope,
    val schemaVersion: Int,
    val generatedAtUtc: String,
    val fixtureNonActions: Int,
    val nonActionsTotal: Int?,
    val excludedNeutralOrNoEntry: Int?,
    val reasonClassCounts: Map<String, Int>,
    val outOfScope: Int,
    val inScopeN: Int,
    val badDirection: Int,
    val nonPositiveEntry: Int,
    val skippedImmature: Int,
    val skippedNoPath: Int,
    val skippedNoAtr: Int,
    val seed: Long,
    val horizonHours: Int,
    val atrInterval: String,
    val pathInterval: String,
    val feeBps: Double,
    val slippageBps: Double,
    val summary: ReplayMetrics.ArmSummary,
    val meanCi: ReplayMetrics.TwoSidedCi,
    val totalCi: ReplayMetrics.TwoSidedCi,
    val consideredDays: Int,
    val rejectionActiveDays: Int,
    val avgEntryDriftPct: Double?,
    val rows: List<RestraintCaseRow>,
    // Eval-only: the restraint measure can NEVER authorize a live/gate change, regardless of the numbers.
    val promotionEligible: Boolean = false,
    val liveEligible: Boolean = false,
) {
    fun render(): String = buildString {
        appendLine("# Offline Decision-Replay VALUE-OF-RESTRAINT (EVAL-ONLY) — B2 always-trade vs the gate")
        appendLine()
        appendLine("- prediction (pre-registered): $prediction")
        appendLine("- fixture: schema v$schemaVersion, generated $generatedAtUtc")
        appendLine("- scope: ${scope.cli} (gate-only = the AI conviction gate: consensus + average-confidence rejections)")
        appendLine("- estimand: deltaR(P_all - P_gate) = sum of simulated net-R over the REJECTED set (taken trades cancel).")
        appendLine("  NEGATIVE => the gate avoided losses (adds value); POSITIVE => it left money on the table.")
        appendLine(
            "- forward horizon: ${horizonHours}h (FIXED, candle-CLOSE capped); exit/cost: tieBreak=SL_FIRST, " +
                "path=$pathInterval, atr=$atrInterval, fees=${feeBps}bps, slip=${slippageBps}bps; bootstrap seed=$seed",
        )
        appendLine()
        appendLine("## Population & scope")
        appendLine("| metric | value |")
        appendLine("|---|---|")
        appendLine("| non_actions in fixture (LONG/SHORT, entry>0) | $fixtureNonActions |")
        appendLine("| non_actions_total (DB, pre-filter) | ${nonActionsTotal ?: "n/a"} |")
        appendLine("| excluded by exporter (NEUTRAL / no entry) | ${excludedNeutralOrNoEntry ?: "n/a"} |")
        appendLine("| out-of-scope (reason class) | $outOfScope |")
        appendLine("| in-scope (entered sim) | $inScopeN |")
        appendLine("| skipped: bad-direction | $badDirection |")
        appendLine("| skipped: non-positive entry | $nonPositiveEntry |")
        appendLine("| skipped: immature (horizon beyond klines) | $skippedImmature |")
        appendLine("| skipped: no-path | $skippedNoPath |")
        appendLine("| skipped: no-ATR | $skippedNoAtr |")
        appendLine("| **scoreableN** | **${summary.scoreableN}** |")
        appendLine()
        appendLine(
            "Sanity: in-scope = scoreableN + immature + no-path + no-ATR; " +
                "fixture = out-of-scope + in-scope + bad-direction + non-positive-entry.",
        )
        appendLine()
        appendLine("## Rejection-reason composition (whole non_actions set)")
        appendLine("| class | count |")
        appendLine("|---|---|")
        for ((k, v) in reasonClassCounts) appendLine("| $k | $v |")
        appendLine()
        appendLine("## Rejected-set outcome (would-be trades the gate declined)")
        appendLine("| metric | value |")
        appendLine("|---|---|")
        appendLine("| scoreableN | ${summary.scoreableN} |")
        appendLine("| win% | ${fmt(summary.winRatePct)} |")
        appendLine("| **netR (= deltaR policy delta)** | **${fmt(summary.netR)}** |")
        appendLine("| avgR | ${fmt(summary.avgR)} |")
        appendLine("| PF | ${pf(summary.pf)} |")
        appendLine("| unresolved (marked-to-market at horizon) | ${summary.unresolvedN} |")
        appendLine("| avg abs entry-drift vs hypothetical_entry_price % | ${avgEntryDriftPct?.let { fmt(it) } ?: "n/a"} |")
        appendLine()
        appendLine("## Confidence intervals (two-sided 95%, UTC-day block bootstrap, seed $seed)")
        appendLine("| estimand | point | 2.5% | 97.5% | n |")
        appendLine("|---|---|---|---|---|")
        appendLine("| mean R / rejected trade | ${fmt(meanCi.point)} | ${fmt(meanCi.lower)} | ${fmt(meanCi.upper)} | ${meanCi.n} rows |")
        appendLine(
            "| **period total deltaR(P_all-P_gate)** | **${fmt(totalCi.point)}** | ${fmt(totalCi.lower)} | " +
                "${fmt(totalCi.upper)} | ${totalCi.n} days |",
        )
        appendLine()
        appendLine("- considered-day universe (taken + in-scope rejected): $consideredDays days; rejection-active: $rejectionActiveDays days.")
        appendLine(
            "- READ: total deltaR 97.5% < 0 => gate adds value (avoided losses); 2.5% > 0 => gate leaves money on " +
                "the table; straddles 0 => no decisive signal (a SIGN at small N, not proof).",
        )
        appendLine()
        appendLine("| promotionEligible | $promotionEligible |")
        appendLine("| liveEligible | $liveEligible |")
        appendLine(
            "> EVAL-ONLY: re-simulated from public klines (the recorded hypothetical_outcome_percent is parity-only); " +
                "an entry-direction sim on the DECLINED set with identical exits/costs — NOT a portfolio simulator, " +
                "and underpowered at small N. It NEVER authorizes a live gate change.",
        )
        appendLine()
        appendLine("## Per-case (rejected trades re-simulated)")
        appendLine("| non_action | symbol | dir | reason class | sigConf | sim R | sim pnl% | recorded pnl%(diag) |")
        appendLine("|---|---|---|---|---|---|---|---|")
        for (c in rows.sortedWith(compareBy({ it.utcDay }, { it.nonActionId }))) {
            appendLine(
                "| ${shortId(c.nonActionId)} | ${c.symbol} | ${c.direction} | ${c.reasonClass} | ${c.signalConfidence?.let(::fmt) ?: "-"} | " +
                    "${optR(c.r)} | ${optR(c.netPnlPct)} | ${optR(c.recordedOutcomePct)} |",
            )
        }
    }

    private fun optR(v: Double?): String = v?.let { fmt(it) } ?: "--"
    private fun fmt(v: Double): String = if (v.isFinite()) String.format("%.3f", v) else "inf"
    private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)
    private fun shortId(id: String): String = if (id.length > 8) id.substring(0, 8) else id
}

/** Rendered, auditable result of one EVAL-ONLY candidate-set backtest (Loop 36). */
internal data class CandidateSetReport(
    val prediction: String,
    val schemaVersion: Int,
    val generatedAtUtc: String,
    val candidatePointsTotal: Int,
    val actionableN: Int,
    val excludedInsufficientProviders: Int,
    val excludedNeutralOrTied: Int,
    val actionableMatchedTaken: Int,
    val fixtureTakenCases: Int,
    val fixtureRejectedNonActions: Int,
    val directionalNonActionsN: Int,
    /** v2 rows matched EXACTLY by (cycle_id, symbol); a stamped row never falls back to the heuristic. */
    val rejectedExactMatched: Int,
    val rejectedHeuristicMatched: Int,
    val rejectedAmbiguous: Int,
    val rejectedUnmatched: Int,
    val rejectedMaxLagMs: Long,
    val scoreableN: Int,
    val skippedImmature: Int,
    val skippedNoPath: Int,
    val skippedNoAtr: Int,
    val skippedZeroStop: Int,
    val seed: Long,
    val horizonHours: Int,
    val consensusRatioThreshold: Double,
    val confThreshold: Double,
    val configMinAvgConfidence: Double,
    val atrInterval: String,
    val pathInterval: String,
    val feeBps: Double,
    val slippageBps: Double,
    val summaries: List<ReplayMetrics.StrategySummary>,
    val restraintDelta: ReplayMetrics.StrategyPairedDelta,
    val selectionDelta: ReplayMetrics.StrategyPairedDelta,
    // Eval-only: the candidate-set backtest can NEVER authorize a live/promotion change, regardless of numbers.
    val promotionEligible: Boolean = false,
    val liveEligible: Boolean = false,
) {
    fun render(): String = buildString {
        appendLine("# Offline Decision-Replay CANDIDATE-SET (EVAL-ONLY) — committee SELECTION vs just-trade-the-trend")
        appendLine()
        appendLine("- prediction (pre-registered): $prediction")
        appendLine("- fixture: schema v$schemaVersion, generated $generatedAtUtc")
        appendLine(
            "- decision space: the FULL actionable committee space; BOTH LONG and SHORT simulated ONCE per point " +
                "through the IDENTICAL ATR exit + cost model; NoAction = 0R.",
        )
        appendLine(
            "- forward horizon: ${horizonHours}h (FIXED, candle-CLOSE capped); exit/cost: tieBreak=SL_FIRST, " +
                "path=$pathInterval, atr=$atrInterval, fees=${feeBps}bps, slip=${slippageBps}bps; seed=$seed",
        )
        appendLine(
            "- consensus reconstruction (mirrors DecisionEngineImpl, trust=1.0): ratio>=${fmt(consensusRatioThreshold)}, " +
                "agreeing-conf>=${fmt(confThreshold)}.",
        )
        appendLine()
        appendLine("## Population & reconciliation")
        appendLine("| metric | value |")
        appendLine("|---|---|")
        appendLine("| candidate_points (all cycle×symbol units) | $candidatePointsTotal |")
        appendLine("| excluded: < ${CandidateGate.MIN_PROVIDERS} resolved providers | $excludedInsufficientProviders |")
        appendLine("| excluded: neutral / tied majority | $excludedNeutralOrTied |")
        appendLine("| **actionable** (>=${CandidateGate.MIN_PROVIDERS} providers + non-tied majority) | **$actionableN** |")
        appendLine("| actionable ∩ taken (EXACT, via source_cycle_id) | $actionableMatchedTaken |")
        appendLine("| actionable − taken (reconstructed rejected space) | ${actionableN - actionableMatchedTaken} |")
        appendLine("| fixture taken cases (cross-ref) | $fixtureTakenCases |")
        appendLine("| fixture rejected non_actions (directional / total) | $directionalNonActionsN / $fixtureRejectedNonActions |")
        appendLine("| └ EXACT-matched by cycle_id (v2 rows) | $rejectedExactMatched |")
        appendLine("| └ HEURISTIC-matched to a rejected point (±10m; null-cycle rows only) | $rejectedHeuristicMatched |")
        appendLine("| └ ambiguous (>1 point in window) | $rejectedAmbiguous |")
        appendLine("| └ UNMATCHED (drift signal) | $rejectedUnmatched |")
        appendLine("| └ max match lag (s) | ${rejectedMaxLagMs / 1000} |")
        appendLine("| **scoreable points** (both dirs sim, matured) | **$scoreableN** |")
        appendLine("| skipped: immature horizon | $skippedImmature |")
        appendLine("| skipped: no-path | $skippedNoPath |")
        appendLine("| skipped: no-ATR (either direction) | $skippedNoAtr |")
        appendLine("| skipped: zero/invalid stop | $skippedZeroStop |")
        appendLine()
        appendLine(
            "> RECONCILIATION (read honestly): `actionable ∩ taken` is EXACT (cycle_id+symbol → decisions). The " +
                "rejected side is EXACT by cycle_id for v2 rows ($rejectedExactMatched) and HEURISTIC only for " +
                "historical null-cycle rows — each matched to the nearest actionable-not-taken point by " +
                "(symbol, ±10m); UNMATCHED ($rejectedUnmatched) + " +
                "ambiguous ($rejectedAmbiguous) are the DRIFT signals (a large count ⇒ the fixture/reconstruction " +
                "diverged — treat the rejected-side results with suspicion). A residual gap is still EXPECTED: the " +
                "live avg-confidence gate MIGRATED 0.58→0.6 within the window (rejection strings show both), so NO " +
                "single threshold recovers the partition exactly. The reconstructed CONSENSUS-GATE is an " +
                "APPROXIMATION + a faithfulness anchor, NOT ground truth.",
        )
        appendLine()
        appendLine("## Per-strategy (full shared scoreable space, N=$scoreableN points)")
        appendLine("| strategy | trades | noAction | action% | exec win% | netR | avgR/pt | avgR/trade | PF |")
        appendLine("|---|---|---|---|---|---|---|---|---|")
        for (s in summaries) {
            appendLine(
                "| ${s.name} | ${s.tradeN} | ${s.noActionN} | ${fmt(s.actionRatePct)} | ${fmt(s.executedWinRatePct)} | " +
                    "${fmt(s.netR)} | ${fmt(s.avgRPerPoint)} | ${fmt(s.avgRPerTrade)} | ${pf(s.pfExecuted)} |",
            )
        }
        appendLine()
        appendLine(
            "## Decision-relevant contrasts (paired ΔR over the shared space; UTC-day block bootstrap, seed " +
                "${ReplayMetrics.BOOTSTRAP_SEED})",
        )
        appendLine("| contrast | meaning | pointsN | uniqueDays | lowBlockN | **total ΔnetR** | mean ΔR | ΔR 95% LB |")
        appendLine("|---|---|---|---|---|---|---|---|")
        appendLine(deltaRow("RESTRAINT", "${restraintDelta.name}−${restraintDelta.vsName}: does abstaining help?", restraintDelta))
        appendLine(deltaRow("SELECTION", "${selectionDelta.name}−${selectionDelta.vsName}: beat just-trade-trend?", selectionDelta))
        appendLine()
        appendLine(
            "- READ: RESTRAINT total ΔnetR > 0 ⇒ abstaining ADDED value (rejected points would've lost); < 0 ⇒ the " +
                "gate left money on the table. SELECTION > 0 ⇒ committee direction beats just-trade-the-4h-trend. " +
                "ΔR 95% LB > 0 = a (weak, small-N) lower-bound signal; straddling 0 = SIGN, not proof.",
        )
        appendLine()
        appendLine(
            "> ⚠️ CAVEATS (eval-only): (1) the reconstructed CONSENSUS-GATE is NEAR-DEGENERATE on this space — by " +
                "construction it ≈ trades the taken + abstains the rejected (that IS the prod partition) ⇒ a " +
                "faithfulness anchor + the LHS of the contrasts; the NEW info is ALWAYS-TRADE / TREND-ONLY / per-" +
                "provider. (2) avg-conf threshold MIGRATED 0.58→0.6 mid-window (primary uses config=" +
                "${fmt(configMinAvgConfidence)}; re-run --candidate-conf-threshold=0.58 as a registered sensitivity). " +
                "(3) ReversalGuard / open-position / cooldown / risk gates are OUT OF SCOPE — a CONVICTION-gate " +
                "reconstruction, NOT a full live-trading replay. (4) N≈$scoreableN points / ONE down→up regime / few " +
                "UTC-days ⇒ SIGN, not proof.",
        )
        appendLine()
        appendLine("| promotionEligible | $promotionEligible |")
        appendLine("| liveEligible | $liveEligible |")
        appendLine(
            "> EVAL-ONLY: re-simulated from PUBLIC klines (no prod-recorded outcome at compute), identical " +
                "exits/costs across strategies; underpowered at small N. It NEVER authorizes a live change.",
        )
    }

    private fun deltaRow(label: String, meaning: String, d: ReplayMetrics.StrategyPairedDelta): String =
        "| $label | $meaning | ${d.pointsN} | ${d.uniqueUtcDays} | ${d.lowBlockN} | **${fmt(d.totalDeltaNetR)}** | " +
            "${fmt(d.meanDeltaR)} | ${fmt(d.ciLowerBound)} |"

    private fun fmt(v: Double): String = if (v.isFinite()) String.format("%.3f", v) else "inf"
    private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)
}
