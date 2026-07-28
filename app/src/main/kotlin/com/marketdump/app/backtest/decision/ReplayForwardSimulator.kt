package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection

/**
 * Shared forward-outcome preparation for the v4 replay modes (trend-sweep / maker-fill): fetches each
 * symbol's ATR + path candles ONCE (public klines via [ExitRuleBacktestRunner.fetchRange] — the harness
 * never opens a DB), then turns every journal point into pre-simulated LONG+SHORT outcomes with BOTH
 * horizons:
 *
 *  - `horizonRealized` — the legacy 48h-capped walk (pass-1 independent scoring convention, identical
 *    to horse-race/candidate-set), and
 *  - `fullTimed`/`fullRealized` — the FULL path to the common observation cutoff with the outcome's
 *    knowable-at timestamp ([ExitRuleBacktestRunner.simulateTimed]) — what the chronological simulator
 *    settles on (an hour-60 exit is FOUND, never invented as unresolved-at-48h).
 *
 * The candidate-set discipline is preserved: entry at the next path candle's open, ATR probed for BOTH
 * directions (a point unusable in either direction is dropped with a counted reason — the shared
 * scoreable set stays uniform for honest paired deltas), zero-stop guard, maturity gate at the 48h
 * cohort-inclusion minimum.
 */
internal class ReplayForwardSimulator(
    private val exit: ExitRuleBacktestRunner,
    private val config: AppConfig,
    private val horizonHours: Int,
    private val cutoffMs: Long,
    /**
     * Upper bound of the path-candle FETCH (defaults to [cutoffMs] — the legacy B1/maker behavior).
     * Gate B2 passes `cutoffMs + pathInterval`: [ExitRuleBacktestRunner.fetchRange] rounds the request
     * end DOWN to the last fully closed interval, so fetching exactly through the economic cutoff can
     * leave the final cohort row permanently immature (its data frontier lands one candle short of
     * `signal + horizon`). The ECONOMIC path truncation below still uses [cutoffMs] unchanged — the
     * extra candle only feeds the maturity check, never a simulated exit (Codex plan review, Loop 38).
     */
    private val fetchThroughMs: Long = cutoffMs,
) {

    data class DirectionalSim(
        val plan: ExitRuleBacktestRunner.ExitPlan,
        val horizonRealized: ExitRuleBacktestRunner.RealizedTrade,
        val fullTimed: ExitRuleBacktestRunner.TimedTouch,
        val fullRealized: ExitRuleBacktestRunner.RealizedTrade,
    )

    data class PreparedPoint(
        val pointKey: String,
        val symbol: String,
        val signalTimeMs: Long,
        val utcDay: Long,
        val entryPrice: Double,
        val entryOpenAtMs: Long,
        val long: DirectionalSim?,
        val short: DirectionalSim?,
        val skippedReason: String?,
    ) {
        val scoreable: Boolean get() = skippedReason == null
        fun simFor(direction: SignalDirection): DirectionalSim? = when (direction) {
            SignalDirection.LONG -> long
            SignalDirection.SHORT -> short
            else -> null
        }
    }

    object SkipReason {
        const val SYMBOL_NOT_PREPARED = "symbol_not_prepared"
        const val IMMATURE_HORIZON = "immature_horizon"
        const val NO_PATH = "no_path"
        const val NO_ATR = "no_atr"
        const val ZERO_STOP = "zero_stop"
    }

    private class SymbolData(
        val atrCandles: List<MarketEvent.CandleUpdate>,
        val pathCandles: List<MarketEvent.CandleUpdate>,
    )

    private val bySymbol = HashMap<String, SymbolData>()

    private val atrIntervalMs: Long =
        (exit.intervalToMinutes(config.exitAtrInterval) ?: 60).toLong() * MS_PER_MINUTE
    private val pathIntervalMs: Long =
        (exit.intervalToMinutes(config.exitBacktestPathInterval) ?: 5).toLong() * MS_PER_MINUTE

    /** Fetch this symbol's ATR + path ranges once, covering [earliestSignalMs]..[latestSignalMs] anchors. */
    suspend fun prepareSymbol(symbol: String, earliestSignalMs: Long, latestSignalMs: Long) {
        val atrStart = earliestSignalMs - (config.exitAtrPeriod + ATR_LOOKBACK_SLACK) * atrIntervalMs
        val atrCandles = exit.fetchRange(symbol, config.exitAtrInterval, atrStart, latestSignalMs)
        val pathStart = earliestSignalMs - pathIntervalMs
        val pathCandles = exit.fetchRange(symbol, config.exitBacktestPathInterval, pathStart, fetchThroughMs)
        bySymbol[symbol] = SymbolData(atrCandles, pathCandles)
    }

    /** Prepared symbols (report diagnostics). */
    fun preparedSymbols(): Set<String> = bySymbol.keys

    /** The ACTUAL fetched data frontier for [symbol]: the last path candle's close, or null when unprepared/empty. */
    fun dataFrontierMs(symbol: String): Long? =
        bySymbol[symbol]?.pathCandles?.lastOrNull()?.let { it.timestamp.toEpochMilliseconds() + pathIntervalMs }

    /**
     * Deterministic fingerprint of the fetched ATR + path windows, one token per symbol — provenance
     * for the report: Bybit occasionally REVISES history, and two runs over "the same" window must be
     * distinguishable when the candles differ. Folds timestamp AND the full OHLCV of every candle
     * (entries/exits depend on open/high/low, not just closes — Codex round-2 P0). Callers append
     * [fingerprintOf] tokens for any EXTRA series they fetched (4h/1d trend candles, 1m maker candles).
     */
    fun klineFingerprint(): String = bySymbol.entries.sortedBy { it.key }.joinToString(" ") { (sym, sd) ->
        "$sym[${fingerprintOf("atr", sd.atrCandles)} ${fingerprintOf("path", sd.pathCandles)}]"
    }

    fun preparePoint(pointKey: String, symbol: String, signalTimeMs: Long): PreparedPoint {
        val utcDay = signalTimeMs / MS_PER_DAY
        fun skipped(reason: String) = PreparedPoint(
            pointKey = pointKey, symbol = symbol, signalTimeMs = signalTimeMs, utcDay = utcDay,
            entryPrice = 0.0, entryOpenAtMs = 0L, long = null, short = null, skippedReason = reason,
        )

        val sd = bySymbol[symbol] ?: return skipped(SkipReason.SYMBOL_NOT_PREPARED)
        // Cohort-inclusion minimum: the point needs at least horizonHours of matured forward data.
        val dataFrontierMs = sd.pathCandles.lastOrNull()?.let { it.timestamp.toEpochMilliseconds() + pathIntervalMs }
        val horizonEnd = signalTimeMs + horizonHours * MS_PER_HOUR
        if (dataFrontierMs == null || dataFrontierMs < horizonEnd) return skipped(SkipReason.IMMATURE_HORIZON)

        // Entry-fill convention for the v4 modes: the first path candle STARTING at/after the signal
        // (fully post-signal — entry at its open). STRICTER than the legacy modes' contains-the-signal
        // convention: that candle's open (and its H/L on the walk path) predate the decision, which
        // backdates entries and can resolve TP/SL on pre-signal price action (Codex review P0). The
        // deployable convention is what Gate B registers.
        val entryIdx = sd.pathCandles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= signalTimeMs }
        if (entryIdx < 0) return skipped(SkipReason.NO_PATH)
        val entryCandle = sd.pathCandles[entryIdx]
        val entryPrice = entryCandle.open
        val entryOpenAtMs = entryCandle.timestamp.toEpochMilliseconds()

        val preEntry = sd.atrCandles.filter { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= signalTimeMs }
        val planLong = exit.atrPlanFor(SignalDirection.LONG, entryPrice, preEntry)
        val planShort = exit.atrPlanFor(SignalDirection.SHORT, entryPrice, preEntry)
        if (planLong == null || planShort == null) return skipped(SkipReason.NO_ATR)
        if (riskPct(entryPrice, planLong) <= 0.0 || riskPct(entryPrice, planShort) <= 0.0) {
            return skipped(SkipReason.ZERO_STOP)
        }

        val fullPath = sd.pathCandles.drop(entryIdx)
            .takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= cutoffMs }
        val horizonPath = fullPath.takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= horizonEnd }
        if (fullPath.isEmpty()) return skipped(SkipReason.NO_PATH)

        fun sim(direction: SignalDirection, plan: ExitRuleBacktestRunner.ExitPlan): DirectionalSim {
            val horizonTouch = exit.simulate(direction, entryPrice, plan, horizonPath)
            val horizonRealized = exit.perTrade(direction, entryPrice, plan, horizonTouch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
            val fullTimed = exit.simulateTimed(direction, entryPrice, plan, fullPath, pathIntervalMs)
            val fullRealized = exit.perTrade(direction, entryPrice, plan, fullTimed.touch, ExitRuleBacktestRunner.TieBreak.SL_FIRST)
            return DirectionalSim(plan, horizonRealized, fullTimed, fullRealized)
        }

        return PreparedPoint(
            pointKey = pointKey,
            symbol = symbol,
            signalTimeMs = signalTimeMs,
            utcDay = utcDay,
            entryPrice = entryPrice,
            entryOpenAtMs = entryOpenAtMs,
            long = sim(SignalDirection.LONG, planLong),
            short = sim(SignalDirection.SHORT, planShort),
            skippedReason = null,
        )
    }

    /**
     * Ad-hoc timed outcome for a NON-market fill (the maker adapter): ATR plan from candles closed by
     * [planAsOfMs] (the original signal — geometry decided at signal time, per the approved spec) but
     * REBASED around the actual [entryPrice]; the walk starts at the first path candle whose START is
     * at/after [entryAtMs] (exits begin only once the fill is knowable — no same-candle fill+exit).
     */
    fun timedOutcome(
        symbol: String,
        direction: SignalDirection,
        entryPrice: Double,
        entryAtMs: Long,
        planAsOfMs: Long,
        friction: ExitRuleBacktestRunner.PerLegFriction? = null,
    ): DirectionalSim? {
        val sd = bySymbol[symbol] ?: return null
        val preEntry = sd.atrCandles.filter { it.timestamp.toEpochMilliseconds() + atrIntervalMs <= planAsOfMs }
        val plan = exit.atrPlanFor(direction, entryPrice, preEntry) ?: return null
        if (riskPct(entryPrice, plan) <= 0.0) return null
        val path = sd.pathCandles
            .filter { it.timestamp.toEpochMilliseconds() >= entryAtMs }
            .takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= cutoffMs }
        if (path.isEmpty()) return null
        val horizonEnd = planAsOfMs + horizonHours * MS_PER_HOUR
        val horizonPath = path.takeWhile { it.timestamp.toEpochMilliseconds() + pathIntervalMs <= horizonEnd }
        val horizonTouch = exit.simulate(direction, entryPrice, plan, horizonPath)
        val horizonRealized = exit.perTrade(direction, entryPrice, plan, horizonTouch, ExitRuleBacktestRunner.TieBreak.SL_FIRST, friction)
        val fullTimed = exit.simulateTimed(direction, entryPrice, plan, path, pathIntervalMs)
        val fullRealized = exit.perTrade(direction, entryPrice, plan, fullTimed.touch, ExitRuleBacktestRunner.TieBreak.SL_FIRST, friction)
        return DirectionalSim(plan, horizonRealized, fullTimed, fullRealized)
    }

    /** 1m candles for the maker fill adapter (fetched on demand; NOT part of Gate B's market path). */
    suspend fun fetchMinuteCandles(symbol: String, fromMs: Long, toMs: Long): List<MarketEvent.CandleUpdate> =
        exit.fetchRange(symbol, "1", fromMs, toMs)

    private fun riskPct(entryPrice: Double, plan: ExitRuleBacktestRunner.ExitPlan): Double =
        kotlin.math.abs(entryPrice - plan.stopLossPrice) / entryPrice * 100.0

    companion object {
        private const val MS_PER_MINUTE = 60_000L
        private const val MS_PER_HOUR = 3_600_000L
        private const val MS_PER_DAY = 86_400_000L

        /** Extra ATR candles beyond period+1 (mirrors DecisionReplayRunner.ATR_LOOKBACK_SLACK). */
        private const val ATR_LOOKBACK_SLACK = 5

        /** One fingerprint token over the FULL OHLCV of a candle series (shared by every v4 report). */
        fun fingerprintOf(label: String, candles: List<MarketEvent.CandleUpdate>): String {
            var h = 1125899906842597L
            for (c in candles) {
                h = 31 * h + c.timestamp.toEpochMilliseconds()
                h = 31 * h + c.open.toRawBits()
                h = 31 * h + c.high.toRawBits()
                h = 31 * h + c.low.toRawBits()
                h = 31 * h + c.close.toRawBits()
                h = 31 * h + c.volume.toRawBits()
            }
            return "$label:${candles.size}@${"%016x".format(h)}"
        }
    }
}
