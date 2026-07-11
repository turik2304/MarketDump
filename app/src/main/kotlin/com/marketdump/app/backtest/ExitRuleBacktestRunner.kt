package com.marketdump.app.backtest

import com.marketdump.app.AppConfigLoader
import com.marketdump.bybit.market.bybitPublicKlineProvider
import com.marketdump.core.api.AnalysisResultRepository
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisMarketSnapshot
import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.ExitKind
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import com.marketdump.storage.di.storageModule
import com.marketdump.strategy.AtrExitPlanner
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import kotlin.math.abs
import kotlin.math.max

/**
 * C.P0 pre-check (MANDATORY before enabling `exitAtrEnabled`): a lookahead-free kline backtest that
 * measures the ATR exit rule against the current fixed +3% TP / 20% SL geometry over recent history,
 * on IDENTICAL entries, so we never flip the flag on faith.
 *
 * Lookahead-free by construction:
 *  - Each entry's ATR is computed from candles up to and INCLUDING the entry candle (all closed at the
 *    decision instant) and NOTHING after — the post-entry path cannot leak into the entry's stop sizing.
 *  - Path simulation begins strictly AFTER the entry candle closes; fetches are capped to the last
 *    fully-closed interval so a still-forming live-edge candle never enters the simulation.
 *
 * It reuses the production [AtrExitPlanner] verbatim, so what it measures is exactly what enabling the
 * flag would trade. Both-touched-in-one-candle is genuinely ambiguous at this resolution, so every arm
 * is reported under BOTH tie-break policies (SL-first = pessimistic, TP-first = optimistic), and the
 * verdict is taken on the risk-normalized R-multiple (ATR and fixed have very different stop distances,
 * so raw notional expectancy is not comparable).
 *
 * Entries are sourced from [AnalysisResultRepository] when enough signal-conditioned entries exist;
 * otherwise it falls back to a deterministic long/short GRID at analysis cadence — which stresses EXIT
 * GEOMETRY ONLY, not signal quality. The active source is printed with the table and must be carried
 * into the ledger.
 */
internal class ExitRuleBacktestRunner(
    private val config: AppConfig,
    private val klineProvider: KlineProvider,
    private val analysisResultRepo: AnalysisResultRepository? = null,
) {
    private val atrPlanner = AtrExitPlanner(config)

    enum class Arm { FIXED, ATR }
    enum class TieBreak { SL_FIRST, TP_FIRST }

    data class ArmStats(
        val arm: Arm,
        val tieBreak: TieBreak,
        val trades: Int,
        val wins: Int,
        val losses: Int,
        val unresolved: Int,
        val winRatePct: Double,
        val avgWinPct: Double,
        val avgLossPct: Double,
        val profitFactor: Double,
        val expectancyPct: Double,
        val avgRMultiple: Double,   // risk-normalized: mean(netPnl% / stop-distance%) over ALL trades (resolved + marked-to-window-end)
        val unresolvedRatePct: Double,
        val avgMaePct: Double,
    )

    data class BacktestReport(
        val symbols: List<String>,
        val windowDays: Int,
        val atrInterval: String,
        val atrPeriod: Int,
        val stopMultiplier: Double,
        val rewardRiskRatio: Double,
        val pathInterval: String,
        val feeBps: Double,
        val slippageBps: Double,
        val entrySource: String,
        val signalConditioned: Boolean,
        val tradesEvaluated: Int,
        val skippedNoAtr: Int,
        val perSymbolTrades: Map<String, Int>,
        val degraded: List<String>,
        val stats: List<ArmStats>,
    ) {
        fun stat(arm: Arm, tieBreak: TieBreak): ArmStats =
            stats.first { it.arm == arm && it.tieBreak == tieBreak }

        fun render(): String = buildString {
            appendLine("=== Exit-rule backtest (C.P0 pre-check) ===")
            appendLine("symbols=$symbols  window=${windowDays}d  atr=$atrInterval×$atrPeriod " +
                "stopMult=$stopMultiplier rr=$rewardRiskRatio  path=$pathInterval  fees=${feeBps}bps slip=${slippageBps}bps")
            appendLine("entries: $entrySource")
            appendLine("trades=$tradesEvaluated (long+short per entry)  skipped(no-ATR)=$skippedNoAtr  perSymbol=$perSymbolTrades")
            if (degraded.isNotEmpty()) appendLine("DEGRADED (fetch failed, excluded): $degraded")
            appendLine()
            appendLine(ROW_FMT.format("arm/tie-break", "N", "win%", "avgWin%", "avgLoss%", "PF", "expect%", "avgR", "unres%", "MAE%"))
            appendLine("-".repeat(98))
            for (arm in Arm.entries) for (tb in TieBreak.entries) {
                val s = stat(arm, tb)
                appendLine(ROW_FMT.format(
                    "${arm.name.lowercase()}/${tb.name.lowercase()}",
                    s.trades.toString(),
                    fmt(s.winRatePct), fmt(s.avgWinPct), fmt(s.avgLossPct),
                    pf(s.profitFactor), fmt(s.expectancyPct), fmt(s.avgRMultiple),
                    fmt(s.unresolvedRatePct), fmt(s.avgMaePct),
                ))
            }
            appendLine()
            // Verdict on the CONSERVATIVE (SL-first) policy, judged on risk-normalized R (not raw %), since
            // the ATR and fixed arms risk very different amounts per trade. ENABLE requires an ABSOLUTE floor
            // (ATR must itself be +EV and clear the PF floor) — not merely beating a possibly-worse fixed arm.
            val atr = stat(Arm.ATR, TieBreak.SL_FIRST)
            val fixed = stat(Arm.FIXED, TieBreak.SL_FIRST)
            val clearsFloor = atr.avgRMultiple > MIN_AVG_R && atr.profitFactor >= MIN_PROFIT_FACTOR
            // Relative bar is risk-normalized avg-R only; PF-vs-fixed is report-only (fixed PF can be +inf
            // when its wide stop is rarely first-touch even after window-end marking — see isEnableEligible).
            val beatsFixed = atr.avgRMultiple > fixed.avgRMultiple
            appendLine("Verdict (SL-first, conservative; ENABLE floor: avg-R > ${fmt(MIN_AVG_R)} AND PF >= ${fmt(MIN_PROFIT_FACTOR)}):")
            appendLine(
                if (isEnableEligible(atr, fixed))
                    "  ENABLE-ELIGIBLE — ATR is +EV and clears the floor (avg-R ${fmt(atr.avgRMultiple)}, PF ${pf(atr.profitFactor)}) " +
                        "and beats fixed (avg-R ${fmt(fixed.avgRMultiple)}, PF ${pf(fixed.profitFactor)}). Re-confirm on " +
                        "signal-conditioned entries before flipping MARKETDUMP_EXIT_ATR_ENABLED."
                else "  DO NOT ENABLE — " +
                    (if (!clearsFloor) "ATR below the absolute floor (avg-R ${fmt(atr.avgRMultiple)}, PF ${pf(atr.profitFactor)}); " else "") +
                    (if (!beatsFixed) "ATR does not beat fixed (avg-R ${fmt(fixed.avgRMultiple)}, PF ${pf(fixed.profitFactor)}); " else "") +
                    "re-tune multipliers (still pre-enable, zero risk) or abort.",
            )
            if (!signalConditioned) {
                appendLine("NOTE: GRID entries test exit geometry, not entry edge — do NOT read win% as live performance.")
            }
        }

        private fun fmt(v: Double): String = String.format("%.3f", v)
        private fun pf(v: Double): String = if (v.isInfinite()) "inf" else String.format("%.3f", v)

        companion object {
            private const val ROW_FMT = "%-20s %5s %7s %8s %9s %6s %8s %7s %7s %7s"

            /** ATR must itself be +EV (risk-normalized) … */
            internal const val MIN_AVG_R = 0.0
            /** … and clear this profit-factor floor — an absolute bar, on top of beating fixed. */
            internal const val MIN_PROFIT_FACTOR = 1.2

            /**
             * ENABLE gate (conservative SL-first arm): ATR must clear the absolute floor (itself +EV AND
             * PF ≥ floor) AND beat fixed on risk-normalized avg-R. The avg-R comparison — NOT profit factor —
             * is the relative bar: fixed PF can be +Infinity when its wide stop is rarely the first touch even
             * after window-end marking, so `atr.profitFactor > fixed.profitFactor` is not a usable gate (it
             * once made the gate unsatisfiable). PF-vs-fixed stays in the printed report for transparency only.
             */
            internal fun isEnableEligible(atr: ArmStats, fixed: ArmStats): Boolean =
                atr.avgRMultiple > MIN_AVG_R && atr.profitFactor >= MIN_PROFIT_FACTOR &&
                    atr.avgRMultiple > fixed.avgRMultiple
        }
    }

    suspend fun run(symbols: List<String>, nowMs: Long): BacktestReport {
        val startMs = nowMs - config.exitBacktestLookbackDays.toLong() * MS_PER_DAY
        val fetched = LinkedHashMap<String, Fetched>()
        val degraded = ArrayList<String>()

        for (symbol in symbols) {
            runCatching {
                val atrCandles = fetchRange(symbol, config.exitAtrInterval, startMs, nowMs)
                val pathCandles = fetchRange(symbol, config.exitBacktestPathInterval, startMs, nowMs)
                val signal = if (analysisResultRepo != null) {
                    val results = analysisResultRepo.findRecent(symbol, SIGNAL_FETCH_LIMIT)
                        .filter { it.timestamp.toEpochMilliseconds() >= startMs }
                    signalEntries(symbol, results, atrCandles)
                } else {
                    emptyList()
                }
                Fetched(atrCandles, pathCandles, signal)
            }.fold(
                onSuccess = { f -> fetched[symbol] = f },
                onFailure = { degraded += symbol },
            )
        }

        // Decide the entry source PER SYMBOL: a symbol with enough signal history uses signal-conditioned
        // entries, others fall back to the grid — so a thin-history symbol is still covered (not skipped).
        val all = ArrayList<TradeEval>()
        var skipped = 0
        val perSymbol = LinkedHashMap<String, Int>()
        val sourceBySymbol = LinkedHashMap<String, String>()
        var anySignal = false
        var anyGrid = false
        for ((symbol, f) in fetched) {
            val signalCount = f.signalEntries.size
            val useSignal = analysisResultRepo != null && signalCount >= MIN_SIGNAL_ENTRIES
            val entries = if (useSignal) f.signalEntries else gridEntries(f.atrCandles)
            sourceBySymbol[symbol] = when {
                useSignal -> { anySignal = true; "signal-conditioned($signalCount)" }
                analysisResultRepo == null -> { anyGrid = true; "grid(no-repo)" }
                else -> { anyGrid = true; "grid($signalCount signals<$MIN_SIGNAL_ENTRIES)" }
            }
            val se = evaluateEntries(symbol, entries, f.atrCandles, f.pathCandles)
            all += se.evals
            skipped += se.skipped
            perSymbol[symbol] = se.evals.size
        }
        val signalConditioned = anySignal && !anyGrid
        val entrySource = sourceBySymbol.entries.joinToString("; ") { "${it.key}=${it.value}" }
            .ifEmpty { "no entries" } + if (anyGrid) "  [grid = exit geometry only]" else ""

        val stats = buildList {
            for (arm in Arm.entries) for (tb in TieBreak.entries) add(aggregate(all, arm, tb))
        }
        return BacktestReport(
            symbols = symbols,
            windowDays = config.exitBacktestLookbackDays,
            atrInterval = config.exitAtrInterval,
            atrPeriod = config.exitAtrPeriod,
            stopMultiplier = config.exitAtrStopMultiplier,
            rewardRiskRatio = config.exitRewardRiskRatio,
            pathInterval = config.exitBacktestPathInterval,
            feeBps = config.exitBacktestFeeBps,
            slippageBps = config.exitBacktestSlippageBps,
            entrySource = entrySource,
            signalConditioned = signalConditioned,
            tradesEvaluated = all.size,
            skippedNoAtr = skipped,
            perSymbolTrades = perSymbol,
            degraded = degraded,
            stats = stats,
        )
    }

    // --- internals (visible for tests in the same module) ---

    /**
     * [atrIndex] = the last ATR candle fully closed at the decision instant → ATR uses `[0..atrIndex]`.
     * [entryTimeMs] = when the decision is actionable; the fill and the path both start at/after it (never
     * at a price from before the signal). For grid entries this is the ATR candle's close; for signal
     * entries it is the signal timestamp.
     */
    internal data class EntryPoint(val atrIndex: Int, val direction: SignalDirection, val entryTimeMs: Long)

    internal data class ExitPlan(val stopLossPrice: Double, val targetPrice: Double)

    internal data class TradeEval(
        val symbol: String,
        val direction: SignalDirection,
        val entryPrice: Double,
        val atr: ExitPlan,
        val fixed: ExitPlan,
        val atrTouch: Touch,
        val fixedTouch: Touch,
    )

    internal data class SymbolEval(val evals: List<TradeEval>, val skipped: Int)

    private class Fetched(
        val atrCandles: List<MarketEvent.CandleUpdate>,
        val pathCandles: List<MarketEvent.CandleUpdate>,
        val signalEntries: List<EntryPoint>,
    )

    internal sealed class Touch(val maePct: Double) {
        class Tp(mae: Double) : Touch(mae)
        class Sl(mae: Double) : Touch(mae)
        class Both(mae: Double) : Touch(mae)
        /** Never hit TP or SL within the path window; [markPrice] = last path candle's close (window-end mark). */
        class Unresolved(mae: Double, val markPrice: Double) : Touch(mae)
    }

    /**
     * [Touch] plus WHEN the outcome became knowable: the CLOSE time (epoch ms) of the resolving candle —
     * conservative (an intra-candle touch is only "known" once the candle closes; the chronological
     * simulator must never react to an exit before that). For Unresolved, [knownAtMs] is the last path
     * candle's close time (the window-end mark instant), or null on an empty path.
     */
    internal data class TimedTouch(val touch: Touch, val knownAtMs: Long?)

    /** Deterministic long/short grid: both directions at each ATR candle from `period`, stepped by cadence. */
    internal fun gridEntries(atrCandles: List<MarketEvent.CandleUpdate>): List<EntryPoint> =
        gridEntries(atrCandles, config)

    /**
     * Candidate-cell-aware grid (ADR-006 §4.6 sweep): uses [cellConfig]'s interval/period/stride so a
     * base runner can generate the correct entries for ANY (interval, period) cell — the no-arg version
     * closes over the runner's own `config` and would mis-generate every non-incumbent cell.
     */
    internal fun gridEntries(atrCandles: List<MarketEvent.CandleUpdate>, cellConfig: AppConfig): List<EntryPoint> {
        val atrIntervalMs = intervalToMinutes(cellConfig.exitAtrInterval)?.times(MS_PER_MINUTE) ?: return emptyList()
        val stride = entryStride(cellConfig)
        val out = ArrayList<EntryPoint>()
        var i = cellConfig.exitAtrPeriod // smallest index where [0..i] holds period+1 candles
        while (i in 0..atrCandles.lastIndex) {
            // Grid decision lands at the candle's close — the moment its OHLC is known.
            val entryTimeMs = atrCandles[i].timestamp.toEpochMilliseconds() + atrIntervalMs
            for (direction in DIRECTIONS) out += EntryPoint(i, direction, entryTimeMs)
            i += stride
        }
        return out
    }

    /**
     * Signal-conditioned entries: each analysis result with a directional signal for [symbol] becomes an
     * entry at the ATR candle in effect at the result's timestamp (the last candle that had closed by then),
     * taking the signal's own direction. Requires the entry candle to be late enough for ATR to compute.
     */
    internal fun signalEntries(symbol: String, results: List<AnalysisResult>, atrCandles: List<MarketEvent.CandleUpdate>): List<EntryPoint> {
        if (atrCandles.isEmpty()) return emptyList()
        val atrIntervalMs = intervalToMinutes(config.exitAtrInterval)?.times(MS_PER_MINUTE) ?: return emptyList()
        val out = ArrayList<EntryPoint>()
        for (result in results) {
            val direction = result.signals
                .firstOrNull { it.symbol == symbol && (it.direction == SignalDirection.LONG || it.direction == SignalDirection.SHORT) }
                ?.direction ?: continue
            val tMs = result.timestamp.toEpochMilliseconds()
            // ATR uses the last candle FULLY CLOSED by the analysis instant (start + interval <= t); the
            // entry time is the signal timestamp itself, so the fill and path begin at/after the signal —
            // never inside the candle still forming around it.
            val idx = atrCandles.indexOfLast { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= tMs }
            if (idx >= config.exitAtrPeriod) out += EntryPoint(idx, direction, tMs)
        }
        return out
    }

    /**
     * Evaluate the given [entries] for one symbol. [atrCandles] and [pathCandles] are OLDEST→NEWEST.
     * Each entry's ATR plan uses candles `[0..entryIndex]` (inclusive) and the path uses candles strictly
     * after the entry candle closes — the lookahead-free contract.
     */
    internal fun evaluateEntries(
        symbol: String,
        entries: List<EntryPoint>,
        atrCandles: List<MarketEvent.CandleUpdate>,
        pathCandles: List<MarketEvent.CandleUpdate>,
    ): SymbolEval {
        val evals = ArrayList<TradeEval>()
        var skipped = 0
        for (entry in entries) {
            if (entry.atrIndex !in atrCandles.indices) continue
            // Fill at the FIRST path candle at/after the decision time (the next obtainable price, never one
            // from before the signal); walk the path — TP/SL touches and MAE — from that same candle. ATR
            // uses only candles [0..atrIndex], all closed by the decision time. Together: lookahead-free.
            val entryCandleIdx = pathCandles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= entry.entryTimeMs }
            if (entryCandleIdx < 0) continue
            val entryPrice = pathCandles[entryCandleIdx].open
            if (entryPrice <= 0.0) continue
            val path = pathCandles.subList(entryCandleIdx, pathCandles.size)
            val preEntry = atrCandles.subList(0, entry.atrIndex + 1)
            val atrPlan = atrPlanFor(entry.direction, entryPrice, preEntry)
            if (atrPlan == null) {
                skipped++
                continue
            }
            val fixedPlan = fixedPlanFor(entry.direction, entryPrice)
            evals += TradeEval(
                symbol = symbol,
                direction = entry.direction,
                entryPrice = entryPrice,
                atr = atrPlan,
                fixed = fixedPlan,
                atrTouch = simulate(entry.direction, entryPrice, atrPlan, path),
                fixedTouch = simulate(entry.direction, entryPrice, fixedPlan, path),
            )
        }
        return SymbolEval(evals, skipped)
    }

    /** Grid evaluation (used by the no-repo path and by tests). */
    internal fun evaluate(symbol: String, atrCandles: List<MarketEvent.CandleUpdate>, pathCandles: List<MarketEvent.CandleUpdate>): SymbolEval =
        evaluateEntries(symbol, gridEntries(atrCandles), atrCandles, pathCandles)

    /** Reuse the production planner so the backtest measures exactly what ENABLE would trade. */
    internal fun atrPlanFor(direction: SignalDirection, entryPrice: Double, preEntryAtrCandles: List<MarketEvent.CandleUpdate>): ExitPlan? =
        atrPlanFor(direction, entryPrice, preEntryAtrCandles, config, atrPlanner)

    /**
     * Candidate-aware overload (ADR-006 §4.6 sweep): plans with an arbitrary [candidateConfig] +
     * [planner] (e.g. `config.copy(...)` paired with a Wilder-RMA planner) instead of the runner's own
     * config/planner. The snapshot key MUST be the candidate's `exitAtrInterval` so the planner resolves
     * the candles it was handed. Eval-only — the live planner still uses the no-arg path above.
     */
    internal fun atrPlanFor(
        direction: SignalDirection,
        entryPrice: Double,
        preEntryAtrCandles: List<MarketEvent.CandleUpdate>,
        candidateConfig: AppConfig,
        planner: AtrExitPlanner,
    ): ExitPlan? {
        val snapshot = AnalysisMarketSnapshot(candlesByInterval = mapOf(candidateConfig.exitAtrInterval to preEntryAtrCandles))
        return when (val r = planner.plan(direction, entryPrice, snapshot)) {
            is AtrExitPlanner.Result.Plan -> ExitPlan(r.stopLossPrice, r.targetPrice)
            is AtrExitPlanner.Result.Unavailable -> null
        }
    }

    /** Current production fixed geometry: SL = entry × (maxRisk%/maxPos%) (~20%), TP = ±3% (DecisionEngineImpl). */
    internal fun fixedPlanFor(direction: SignalDirection, entryPrice: Double): ExitPlan {
        val slFraction = config.maxRiskPerTradePercent / config.maxPositionSizePercent
        return when (direction) {
            SignalDirection.SHORT -> ExitPlan(entryPrice * (1.0 + slFraction), entryPrice * 0.97)
            else -> ExitPlan(entryPrice * (1.0 - slFraction), entryPrice * 1.03)
        }
    }

    /** First-touch walk over the post-entry path; tracks max adverse excursion until resolution. */
    internal fun simulate(direction: SignalDirection, entryPrice: Double, plan: ExitPlan, path: List<MarketEvent.CandleUpdate>): Touch =
        simulateTimed(direction, entryPrice, plan, path).touch

    /**
     * [simulate] + outcome-known timestamps (additive — [simulate] delegates here; identical walk,
     * byte-identical Touch results). [pathIntervalMs] converts the resolving candle's START to its
     * CLOSE (start + interval); the chronological simulator needs that instant to settle exits
     * causally before later signals.
     */
    internal fun simulateTimed(
        direction: SignalDirection,
        entryPrice: Double,
        plan: ExitPlan,
        path: List<MarketEvent.CandleUpdate>,
        pathIntervalMs: Long = (intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * MS_PER_MINUTE,
    ): TimedTouch {
        var worstAdverse = 0.0
        for (c in path) {
            val adverse = if (direction == SignalDirection.SHORT) {
                (c.high - entryPrice) / entryPrice * 100.0
            } else {
                (entryPrice - c.low) / entryPrice * 100.0
            }
            if (adverse > worstAdverse) worstAdverse = adverse

            val tpHit: Boolean
            val slHit: Boolean
            if (direction == SignalDirection.SHORT) {
                tpHit = c.low <= plan.targetPrice
                slHit = c.high >= plan.stopLossPrice
            } else {
                tpHit = c.high >= plan.targetPrice
                slHit = c.low <= plan.stopLossPrice
            }
            val knownAt = c.timestamp.toEpochMilliseconds() + pathIntervalMs
            if (tpHit && slHit) return TimedTouch(Touch.Both(worstAdverse), knownAt)
            if (tpHit) return TimedTouch(Touch.Tp(worstAdverse), knownAt)
            if (slHit) return TimedTouch(Touch.Sl(worstAdverse), knownAt)
        }
        // Never resolved: mark to the window-end price (last path candle's close; entry if the path is empty).
        return TimedTouch(
            Touch.Unresolved(worstAdverse, path.lastOrNull()?.close ?: entryPrice),
            path.lastOrNull()?.let { it.timestamp.toEpochMilliseconds() + pathIntervalMs },
        )
    }

    /**
     * Net % return on notional after per-leg fees and slippage — the ONE execution-cost model
     * every simulation path (sweep arms, ratchet, NonActionScoringWorker, replay modes) routes
     * through. v2: [exitKind] selects the EXIT-leg fee, so a resting-limit TP can be
     * maker-priced while the market SL stays taker; UNRESOLVED (mark-to-window) and REVERSAL
     * closes are costed taker, conservatively. Defaults are byte-identical to the legacy model:
     * all three fee knobs default to `exitBacktestFeeBps`, so entry+exit still sum to the old
     * `2 × feeBps` for every kind until an operator splits them.
     */
    internal fun netPnlPercent(
        direction: SignalDirection,
        entryPrice: Double,
        exitPrice: Double,
        exitKind: ExitKind = ExitKind.UNRESOLVED,
        friction: PerLegFriction? = null,
    ): Double {
        // Per-leg friction override (maker-fill replay): a maker fill executes AT its own quote ⇒ zero
        // entry slippage; a resting-limit TP exits at its own price ⇒ zero exit slippage; the market SL
        // keeps taker fee + slippage. null (the default everywhere else) = the legacy body, byte-identical.
        val entrySlip: Double
        val exitSlip: Double
        val entryFeeBps: Double
        val exitFeeBps: Double
        if (friction != null) {
            entrySlip = friction.entrySlippageBps / BPS_PER_UNIT
            entryFeeBps = friction.entryFeeBps
            when (exitKind) {
                ExitKind.TP -> {
                    exitFeeBps = friction.tpFeeBps
                    exitSlip = friction.tpSlippageBps / BPS_PER_UNIT
                }
                ExitKind.SL, ExitKind.UNRESOLVED, ExitKind.REVERSAL -> {
                    exitFeeBps = friction.slFeeBps
                    exitSlip = friction.slSlippageBps / BPS_PER_UNIT
                }
            }
        } else {
            val slip = config.exitBacktestSlippageBps / BPS_PER_UNIT
            entrySlip = slip
            exitSlip = slip
            // Null split-fee = follow the legacy single fee (keeps copy(exitBacktestFeeBps = x) moving
            // all legs — the byte-identical v1 contract).
            entryFeeBps = config.exitBacktestEntryFeeBps ?: config.exitBacktestFeeBps
            exitFeeBps = when (exitKind) {
                ExitKind.TP -> config.exitBacktestTpFeeBps ?: config.exitBacktestFeeBps
                ExitKind.SL, ExitKind.UNRESOLVED, ExitKind.REVERSAL -> config.exitBacktestSlFeeBps ?: config.exitBacktestFeeBps
            }
        }
        val roundTripFeePct = (entryFeeBps + exitFeeBps) / BPS_PER_UNIT * 100.0
        return if (direction == SignalDirection.SHORT) {
            val fillEntry = entryPrice * (1.0 - entrySlip) // sell lower
            val fillExit = exitPrice * (1.0 + exitSlip)    // buy back higher
            (fillEntry - fillExit) / fillEntry * 100.0 - roundTripFeePct
        } else {
            val fillEntry = entryPrice * (1.0 + entrySlip) // buy higher
            val fillExit = exitPrice * (1.0 - exitSlip)    // sell lower
            (fillExit - fillEntry) / fillEntry * 100.0 - roundTripFeePct
        }
    }

    /**
     * Per-leg fee/slippage override for [netPnlPercent]/[perTrade] — used ONLY by the maker-fill replay
     * (Gate A). Everything else passes null and gets the legacy config-driven model unchanged.
     */
    internal data class PerLegFriction(
        val entryFeeBps: Double,
        val tpFeeBps: Double,
        val slFeeBps: Double,
        val entrySlippageBps: Double,
        val tpSlippageBps: Double,
        val slSlippageBps: Double,
    )

    internal data class RealizedTrade(
        val netPnlPct: Double,
        val rMultiple: Double?,   // null when stop distance is 0 (no risk normalization possible)
        val maePct: Double,
        val unresolved: Boolean,
    )

    /** How a breakeven-ratchet trade resolved — lets the report show the mechanism, not just net PnL. */
    internal enum class RatchetExit { TAKE_PROFIT, RATCHETED_STOP, ORIGINAL_STOP, UNRESOLVED }

    internal data class RatchetResult(val realized: RealizedTrade, val exit: RatchetExit)

    /**
     * Resolve ONE trade's realized economics under [tieBreak] — the single source of truth shared by
     * [aggregate] and the ADR-006 sweep. Exit price: TP→target, SL→stop, Both→tie-break, Unresolved→
     * window-end mark. Caller buckets win/loss by `netPnlPct > 0` (unresolved is a diagnostic flag).
     */
    internal fun perTrade(
        direction: SignalDirection,
        entryPrice: Double,
        plan: ExitPlan,
        touch: Touch,
        tieBreak: TieBreak,
        friction: PerLegFriction? = null,
    ): RealizedTrade {
        val riskPct = abs(entryPrice - plan.stopLossPrice) / entryPrice * 100.0
        var unresolved = false
        val exitKind: ExitKind
        val exitPrice = when (resolve(touch, tieBreak)) {
            Outcome.WIN -> {
                exitKind = ExitKind.TP
                plan.targetPrice
            }
            Outcome.LOSS -> {
                exitKind = ExitKind.SL
                plan.stopLossPrice
            }
            Outcome.UNRESOLVED -> {
                unresolved = true
                exitKind = ExitKind.UNRESOLVED
                (touch as Touch.Unresolved).markPrice
            }
        }
        val pnl = netPnlPercent(direction, entryPrice, exitPrice, exitKind, friction)
        return RealizedTrade(
            netPnlPct = pnl,
            rMultiple = if (riskPct > 0.0) pnl / riskPct else null,
            maePct = touch.maePct,
            unresolved = unresolved,
        )
    }

    /**
     * Breakeven-ratchet variant of [simulate], returning realized economics DIRECTLY — a Touch category is
     * insufficient because the ratcheted stop's exit price (entry ± [lockR]×risk) differs from the original
     * [ExitPlan.stopLossPrice]. Eval-only; the initial SL/TP geometry is [plan] (the frozen ATR exit, ADR-006
     * §4.1) and is NOT mutated.
     *
     * Per-candle: exits are checked FIRST against the CURRENT stop + the (fixed) TP; a candle that straddles
     * both resolves **SL-first** (pessimistic). If no exit, and the candle's CLOSE has reached +[triggerR]
     * favorable (R measured vs the ORIGINAL stop distance), the stop ratchets to entry ± [lockR]×risk for
     * SUBSEQUENT candles only (**next-candle activation** — no intrabar peeking) and only ever TIGHTENS toward
     * price (never loosens). R-multiple is normalized by the ORIGINAL entry-time risk, matching [perTrade], so
     * the static and ratchet arms are directly comparable.
     */
    internal fun simulateBreakevenRatchet(
        direction: SignalDirection,
        entryPrice: Double,
        plan: ExitPlan,
        path: List<MarketEvent.CandleUpdate>,
        triggerR: Double,
        lockR: Double,
    ): RatchetResult {
        val riskDistance = abs(entryPrice - plan.stopLossPrice)
        val riskPct = riskDistance / entryPrice * 100.0
        // Degenerate (no risk distance) → no ratchet is meaningful; fall back to the static walk + classify.
        if (riskPct <= 0.0) {
            val touch = simulate(direction, entryPrice, plan, path)
            val cat = when (touch) {
                is Touch.Tp -> RatchetExit.TAKE_PROFIT
                is Touch.Sl, is Touch.Both -> RatchetExit.ORIGINAL_STOP
                is Touch.Unresolved -> RatchetExit.UNRESOLVED
            }
            return RatchetResult(perTrade(direction, entryPrice, plan, touch, TieBreak.SL_FIRST), cat)
        }
        var stop = plan.stopLossPrice
        var ratcheted = false
        var worstAdverse = 0.0
        var exitPrice: Double? = null
        var exitCat = RatchetExit.UNRESOLVED
        for (c in path) {
            val adverse = if (direction == SignalDirection.SHORT) {
                (c.high - entryPrice) / entryPrice * 100.0
            } else {
                (entryPrice - c.low) / entryPrice * 100.0
            }
            if (adverse > worstAdverse) worstAdverse = adverse

            val tpHit: Boolean
            val slHit: Boolean
            if (direction == SignalDirection.SHORT) {
                tpHit = c.low <= plan.targetPrice
                slHit = c.high >= stop
            } else {
                tpHit = c.high >= plan.targetPrice
                slHit = c.low <= stop
            }
            // SL-first (pessimistic): a candle straddling both the CURRENT stop and the TP resolves as the stop.
            if (slHit) {
                exitPrice = stop
                exitCat = if (ratcheted) RatchetExit.RATCHETED_STOP else RatchetExit.ORIGINAL_STOP
                break
            }
            if (tpHit) { exitPrice = plan.targetPrice; exitCat = RatchetExit.TAKE_PROFIT; break }

            // Ratchet on the candle CLOSE (favorable R vs ORIGINAL risk) — effective from the NEXT candle.
            if (!ratcheted) {
                val favorableR = if (direction == SignalDirection.SHORT) {
                    (entryPrice - c.close) / riskDistance
                } else {
                    (c.close - entryPrice) / riskDistance
                }
                if (favorableR >= triggerR) {
                    val locked = if (direction == SignalDirection.SHORT) {
                        entryPrice - lockR * riskDistance
                    } else {
                        entryPrice + lockR * riskDistance
                    }
                    // Tighten only (toward price): SHORT tightens by lowering the stop, LONG by raising it.
                    stop = if (direction == SignalDirection.SHORT) minOf(stop, locked) else maxOf(stop, locked)
                    ratcheted = true
                }
            }
        }
        val unresolved = exitPrice == null
        val resolvedExit = exitPrice ?: (path.lastOrNull()?.close ?: entryPrice)
        val ratchetExitKind = when (exitCat) {
            RatchetExit.TAKE_PROFIT -> ExitKind.TP
            RatchetExit.RATCHETED_STOP, RatchetExit.ORIGINAL_STOP -> ExitKind.SL
            RatchetExit.UNRESOLVED -> ExitKind.UNRESOLVED
        }
        val pnl = netPnlPercent(direction, entryPrice, resolvedExit, ratchetExitKind)
        return RatchetResult(
            RealizedTrade(
                netPnlPct = pnl,
                rMultiple = pnl / riskPct, // riskPct > 0 here
                maePct = worstAdverse,
                unresolved = unresolved,
            ),
            exitCat,
        )
    }

    private fun aggregate(evals: List<TradeEval>, arm: Arm, tieBreak: TieBreak): ArmStats {
        val winPnls = ArrayList<Double>()
        val lossPnls = ArrayList<Double>()
        val rMultiples = ArrayList<Double>()
        val maes = ArrayList<Double>()
        var unresolved = 0
        for (e in evals) {
            val plan = if (arm == Arm.FIXED) e.fixed else e.atr
            val touch = if (arm == Arm.FIXED) e.fixedTouch else e.atrTouch
            // perTrade is the single source of truth shared with the ADR-006 sweep. Bucketing is unchanged:
            // realized sign (netPnl% > 0 → win), unresolved stays a diagnostic counter, MAE from the touch.
            val rt = perTrade(e.direction, e.entryPrice, plan, touch, tieBreak)
            maes += rt.maePct
            if (rt.unresolved) unresolved++
            if (rt.netPnlPct > 0.0) winPnls += rt.netPnlPct else lossPnls += rt.netPnlPct
            if (rt.rMultiple != null) rMultiples += rt.rMultiple
        }
        val grossWin = winPnls.sum()
        val grossLoss = lossPnls.sum() // <= 0
        val profitFactor = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val resolved = winPnls.size + lossPnls.size
        return ArmStats(
            arm = arm,
            tieBreak = tieBreak,
            trades = evals.size,
            wins = winPnls.size,
            losses = lossPnls.size,
            unresolved = unresolved,
            winRatePct = if (resolved > 0) winPnls.size.toDouble() / resolved * 100.0 else 0.0,
            avgWinPct = if (winPnls.isNotEmpty()) winPnls.average() else 0.0,
            avgLossPct = if (lossPnls.isNotEmpty()) lossPnls.average() else 0.0,
            profitFactor = profitFactor,
            expectancyPct = if (resolved > 0) (grossWin + grossLoss) / resolved else 0.0,
            avgRMultiple = if (rMultiples.isNotEmpty()) rMultiples.average() else 0.0,
            unresolvedRatePct = if (evals.isNotEmpty()) unresolved.toDouble() / evals.size * 100.0 else 0.0,
            avgMaePct = if (maes.isNotEmpty()) maes.average() else 0.0,
        )
    }

    private enum class Outcome { WIN, LOSS, UNRESOLVED }

    private fun resolve(touch: Touch, tieBreak: TieBreak): Outcome = when (touch) {
        is Touch.Tp -> Outcome.WIN
        is Touch.Sl -> Outcome.LOSS
        is Touch.Both -> if (tieBreak == TieBreak.TP_FIRST) Outcome.WIN else Outcome.LOSS
        is Touch.Unresolved -> Outcome.UNRESOLVED
    }

    private fun entryStride(cellConfig: AppConfig): Int {
        val atrMinutes = intervalToMinutes(cellConfig.exitAtrInterval) ?: 1
        return max(1, (cellConfig.analysisCycleIntervalMinutes / atrMinutes).toInt())
    }

    /**
     * Page Bybit history backwards through [KlineProvider] (limit-capped per call) until the window
     * `[startMs, endMs]` is covered. [endMs] is first capped to the last fully-closed interval so the
     * current still-forming candle is never requested (it would otherwise be returned and — with
     * `endTimeMs` set — wrongly marked confirmed, per F6). De-duplicates by start time; OLDEST→NEWEST.
     */
    internal suspend fun fetchRange(symbol: String, interval: String, startMs: Long, endMs: Long): List<MarketEvent.CandleUpdate> {
        val intervalMs = intervalToMinutes(interval)?.times(MS_PER_MINUTE)
        // Last instant strictly before the currently-forming candle of this interval begins.
        val safeEnd = if (intervalMs != null && intervalMs > 0) (endMs / intervalMs) * intervalMs - 1 else endMs
        if (safeEnd < startMs) return emptyList()

        val byStart = sortedMapOf<Long, MarketEvent.CandleUpdate>()
        var cursorEnd = safeEnd
        var pages = 0
        while (cursorEnd > startMs && pages < MAX_PAGES) {
            pages++
            val page = klineProvider.getKlines(
                symbol = symbol,
                interval = interval,
                limit = PAGE_LIMIT,
                startTimeMs = startMs,
                endTimeMs = cursorEnd,
            )
            if (page.isEmpty()) break
            // Store only CONFIRMED (closed) candles — the backtest must never size ATR or walk a path on a
            // still-forming candle. The provider marks confirmation by the EXCHANGE clock, so even if the
            // host-clock-derived end-cap let the forming candle slip through, it arrives confirmed=false and
            // is dropped here. (The cursor below still uses the raw page, so pagination is unaffected.)
            for (c in page) if (c.confirmed) byStart[c.timestamp.toEpochMilliseconds()] = c
            val oldest = page.first().timestamp.toEpochMilliseconds() // page is oldest→newest
            if (oldest <= startMs || page.size < PAGE_LIMIT) break
            val nextEnd = oldest - 1
            if (nextEnd >= cursorEnd) break // no progress guard
            cursorEnd = nextEnd
        }
        return byStart.values.toList()
    }

    // Exact interval → minutes: numeric codes, "D" (1440), "W" (10080). "M" is intentionally absent —
    // calendar months are variable-length, so a monthly ATR/path interval is unsupported and the guarded
    // callers (gridEntries / signalEntries / fetchRange) safely yield nothing rather than approximate.
    internal fun intervalToMinutes(code: String): Int? = when (code.uppercase()) {
        "D" -> 1_440
        "W" -> 10_080
        else -> code.toIntOrNull()
    }

    private companion object {
        val DIRECTIONS = listOf(SignalDirection.LONG, SignalDirection.SHORT)
        const val MS_PER_MINUTE = 60_000L
        const val MS_PER_DAY = 24L * 60L * 60L * 1_000L
        const val BPS_PER_UNIT = 10_000.0
        const val PAGE_LIMIT = 1_000   // Bybit linear kline max per request
        const val MAX_PAGES = 150      // backstop: 150×1000 candles ≈ 100d at 1m (covers long 1-min windows; the 21d default exits at startMs well before this)
        const val SIGNAL_FETCH_LIMIT = 500
        const val MIN_SIGNAL_ENTRIES = 20 // below this, signal history is too thin → grid (mechanics-only)
    }
}

/**
 * CLI entry for `./gradlew :app:exitBacktest`. Reads tuning from the same `MARKETDUMP_EXIT_*` env/props
 * as the app (so operators re-tune multipliers and re-run with zero trading risk), fetches PUBLIC klines
 * only (no credentials, paper-safe by construction), and prints the comparison table.
 *
 * If a database is reachable (DB_HOST/DB_PORT/DB_NAME/DB_USER/DB_PASSWORD) it sources signal-conditioned
 * entries from analysis history; otherwise it falls back to the deterministic grid (mechanics-only) and
 * says so. Optional program args override the symbol list (default BTCUSDT, ETHUSDT).
 */
fun main(args: Array<String>) = runBlocking {
    val config = AppConfigLoader.load()
    val symbols = if (args.isNotEmpty()) args.toList() else listOf("BTCUSDT", "ETHUSDT")

    // Isolated Koin so storage's createdAtStart DB init runs here; if no DB is reachable we fall back to grid.
    val koinApp = runCatching { koinApplication { modules(storageModule) } }.getOrNull()
    if (koinApp == null) {
        println("exitBacktest: no DB reachable — using deterministic GRID entries (mechanics-only). " +
            "Set DB_HOST/DB_PORT/DB_NAME/DB_USER/DB_PASSWORD to source signal-conditioned entries.")
    }
    val repo = koinApp?.koin?.get<AnalysisResultRepository>()

    val httpClient = HttpClient(CIO)
    try {
        val klineProvider = bybitPublicKlineProvider(httpClient, config.bybitMode)
        val report = ExitRuleBacktestRunner(config, klineProvider, repo).run(symbols, System.currentTimeMillis())
        println(report.render())
    } finally {
        httpClient.close()
        koinApp?.close()
    }
}
