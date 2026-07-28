package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.strategy.TrendDirectionRule

/**
 * Shared dark-cohort preparation for the trend gate modes — Gate B1 (`--mode=trend-sweep`,
 * [TrendSweepRunner]) and Gate B2 (`--mode=trend-replication`, [TrendReplicationRunner]).
 *
 * Extracted VERBATIM from TrendSweep (Loop 38): population integrity guards (duplicate dark keys,
 * duplicate/unparseable committee rows, timing stamps), [DarkRow] mapping, 4h/1d kline fetches, the
 * fail-closed live==replay parity audit (incl. the registered explained-no-read semantics + 1% cap),
 * and forward-point preparation. Selection and pass/bar logic deliberately live in the runners —
 * this layer decides NOTHING about arms or economics.
 */
internal object TrendReplayCohort {

    /** Pre-registered live==replay slope tolerance (%/candle). Exceeding it fails a primary run CLOSED. */
    const val PARITY_SLOPE_TOLERANCE_PCT = 1e-4

    /**
     * Registered cap on EXPLAINED no-reads (2026-07-27 amendment): more than this fraction of
     * the cohort (min 1 row) fails a primary run closed — per-row explanations must stay rare.
     */
    const val EXPLAINED_NO_READ_CAP_FRACTION = 0.01

    internal data class DarkRow(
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

    internal class Prepared(
        val rows: List<DarkRow>,
        val committeeByKey: Map<String, List<ReplayDirectionEvaluation>>,
        val c4hBySymbol: Map<String, List<com.marketdump.core.model.MarketEvent.CandleUpdate>>,
        val c1dBySymbol: Map<String, List<com.marketdump.core.model.MarketEvent.CandleUpdate>>,
        val parityChecked: Int,
        val parityConsistentNoRead: Int,
        val maxDriftPct: Double,
        val explainedNoReads: List<String>,
        val explainedNoReadKeys: Set<String>,
        val explainedNoReadCap: Int,
        val prepared: Map<DarkRow, ReplayForwardSimulator.PreparedPoint>,
        val scoreable: Map<DarkRow, ReplayForwardSimulator.PreparedPoint>,
        val skipCounts: Map<String, Int>,
    )

    /**
     * Validate [populationRows] (the caller's pre-selected dark population), fetch klines, run the
     * parity audit, and prepare forward points. Fails closed on every integrity violation with the
     * EXACT Gate-B1 messages. [forward] is caller-constructed (B1 = default fetch bound; B2 = the
     * `cutoff + pathInterval` maturity-correct bound).
     */
    suspend fun validateAndPrepare(
        fixture: ReplayFixture,
        populationRows: List<ReplayDirectionEvaluation>,
        exit: ExitRuleBacktestRunner,
        forward: ReplayForwardSimulator,
    ): Prepared {
        require(fixture.schemaVersion >= 4) { "trend gate modes require a schema v4 fixture (direction_evaluations)" }
        val allEvals = fixture.directionEvaluations
        require(allEvals.isNotEmpty()) { "fixture has no direction_evaluations — re-export after the v2 dark deploy" }

        val dupKeys = populationRows.groupBy { "${it.cycleId}:${it.symbol}" }.filterValues { it.size > 1 }.keys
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
        val badTiming = populationRows.filter { it.featureAsOfMs == null || it.featureAsOfMs > it.evaluatedAtMs }
        require(badTiming.isEmpty()) {
            "PRIMARY RUN INVALID: ${badTiming.size} dark row(s) with null or post-signal feature_as_of " +
                "(${badTiming.take(3).map { "${it.cycleId}:${it.symbol}" }}) — journal corruption, fail closed."
        }
        val rows = populationRows.map { e ->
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

        // ---------- prepared points ----------
        val prepared = rows.associateWith { forward.preparePoint(it.key, it.symbol, it.evaluatedAtMs) }
        val scoreable = prepared.filterValues { it.scoreable }
        val skipCounts = prepared.values.filter { !it.scoreable }.groupingBy { it.skippedReason ?: "?" }.eachCount()

        return Prepared(
            rows = rows,
            committeeByKey = committeeByKey,
            c4hBySymbol = c4hBySymbol,
            c1dBySymbol = c1dBySymbol,
            parityChecked = parityChecked,
            parityConsistentNoRead = parityConsistentNoRead,
            maxDriftPct = maxDriftPct,
            explainedNoReads = explainedNoReads,
            explainedNoReadKeys = explainedNoReadKeys,
            explainedNoReadCap = explainedNoReadCap,
            prepared = prepared,
            scoreable = scoreable,
            skipCounts = skipCounts,
        )
    }

    private const val KLINE_SLACK = 6
}
