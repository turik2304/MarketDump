package com.marketdump.strategy

import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import kotlin.math.abs

/**
 * The ONE shared mechanical trend primitive (v2 engine rebuild). Both the live
 * [TrendDirectionSource] and the offline replay harness (`ReplayFeatures`/`HorseRaceArms`
 * in `:app`) call THIS implementation, so live decisions and the offline sweep that
 * authorized them can never drift at a candle boundary — candle parity is the #1
 * correctness requirement of the rebuild.
 *
 * Pure and clock-free: candles + an explicit `asOfMs` in, an [Evaluation] out. No IO,
 * no AppConfig. Owns, verbatim from the replay harness (parity-locked by tests):
 * candle confirmation + the 60s availability buffer ([usableCandles]), the 14-candle
 * least-squares slope as percent of mean close ([slopePercent]), sign→direction mapping
 * ([directionOf]), the daily-agreement variant, exact-flat/missing-data behavior, and
 * the minimum-|slope| floor veto.
 */
object TrendDirectionRule {

    /** Slope regression window, in candles — equals the replay harness's `VOL_WINDOW`. */
    const val SLOPE_WINDOW: Int = 14

    /** Availability buffer: a candle must have CLOSED at least this long before `asOf` to count. */
    const val AVAILABILITY_BUFFER_MS: Long = 60_000L

    const val FOUR_HOUR_INTERVAL_MS: Long = 240 * 60_000L
    const val DAILY_INTERVAL_MS: Long = 1_440 * 60_000L

    /** Why an evaluation produced no direction. `wire` is the stable persistence string. */
    enum class NoDirectionReason(val wire: String) {
        INSUFFICIENT_HISTORY("insufficient_kline_history"),
        EXACT_FLAT("exact_flat_slope"),
        BELOW_SLOPE_FLOOR("below_slope_floor"),
        DAILY_DISAGREEMENT("daily_disagreement"),
    }

    /**
     * One evaluation. Exactly one of [direction]/[reason] is non-null. [slope4hPct]
     * survives a floor/agreement veto so callers can persist the PRE-VETO considered
     * direction ([directionOf] of it) for restraint counterfactuals.
     */
    data class Evaluation(
        val direction: SignalDirection?,
        val reason: NoDirectionReason?,
        val slope4hPct: Double?,
        val slope1dPct: Double?,
    ) {
        init {
            require((direction == null) != (reason == null)) {
                "exactly one of direction/reason must be set (direction=$direction, reason=$reason)"
            }
        }
    }

    /**
     * Evaluate the trend rule at [asOfMs]. [candles4h]/[candles1d] may include forming or
     * post-asOf candles — [usableCandles] filters both (confirmed + closed 60s before asOf),
     * so callers may pass raw provider output. [candles1d] is only consulted for
     * [TrendVariant.FOUR_HOUR_DAILY_AGREEMENT]; a flat or missing daily slope under that
     * variant is a veto (the daily did not confirm), never a silent pass.
     */
    fun evaluate(
        candles4h: List<MarketEvent.CandleUpdate>,
        candles1d: List<MarketEvent.CandleUpdate>,
        asOfMs: Long,
        variant: TrendVariant,
        minAbsSlopePct: Double,
    ): Evaluation {
        require(minAbsSlopePct >= 0.0) { "minAbsSlopePct must be >= 0, was $minAbsSlopePct" }

        val slope4h = slopePercent(usableCandles(candles4h, FOUR_HOUR_INTERVAL_MS, asOfMs), SLOPE_WINDOW)
            ?: return Evaluation(null, NoDirectionReason.INSUFFICIENT_HISTORY, null, null)
        val direction4h = directionOf(slope4h)
            ?: return Evaluation(null, NoDirectionReason.EXACT_FLAT, slope4h, null)
        if (abs(slope4h) < minAbsSlopePct) {
            return Evaluation(null, NoDirectionReason.BELOW_SLOPE_FLOOR, slope4h, null)
        }

        if (variant == TrendVariant.FOUR_HOUR_DAILY_AGREEMENT) {
            val slope1d = slopePercent(usableCandles(candles1d, DAILY_INTERVAL_MS, asOfMs), SLOPE_WINDOW)
                ?: return Evaluation(null, NoDirectionReason.INSUFFICIENT_HISTORY, slope4h, null)
            val direction1d = directionOf(slope1d)
            if (direction1d != direction4h) {
                return Evaluation(null, NoDirectionReason.DAILY_DISAGREEMENT, slope4h, slope1d)
            }
            return Evaluation(direction4h, null, slope4h, slope1d)
        }

        return Evaluation(direction4h, null, slope4h, null)
    }

    /** Sign→direction: `> 0 ⇒ LONG`, `< 0 ⇒ SHORT`, null/exact-flat ⇒ null. Never coerces a side. */
    fun directionOf(slopePct: Double?): SignalDirection? = when {
        slopePct == null -> null
        slopePct > 0.0 -> SignalDirection.LONG
        slopePct < 0.0 -> SignalDirection.SHORT
        else -> null
    }

    /**
     * Lookahead-safe candle window: keep CONFIRMED candles whose CLOSE (`open + intervalMs`)
     * is at-or-before `asOfMs - 60s`; OLDEST→NEWEST. Verbatim semantics of the replay
     * harness's `usableAtEntry` (which now delegates here).
     */
    fun usableCandles(
        candles: List<MarketEvent.CandleUpdate>,
        intervalMs: Long,
        asOfMs: Long,
    ): List<MarketEvent.CandleUpdate> {
        val cut = asOfMs - AVAILABILITY_BUFFER_MS
        return candles
            .filter { it.confirmed && it.timestamp.toEpochMilliseconds() + intervalMs <= cut }
            .sortedBy { it.timestamp.toEpochMilliseconds() }
    }

    /**
     * Least-squares slope of closes per candle, as percent of mean close, over the last [n]
     * candles. Null if fewer than [n] candles or a degenerate window. Verbatim semantics of
     * the replay harness's `trendSlopePercent` (which now delegates here).
     */
    fun slopePercent(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
        if (candles.size < n) return null
        val closes = candles.subList(candles.size - n, candles.size).map { it.close }
        val meanX = (closes.size - 1) / 2.0
        val meanY = closes.average()
        var cov = 0.0
        var varX = 0.0
        for (i in closes.indices) {
            val dx = i - meanX
            cov += dx * (closes[i] - meanY)
            varX += dx * dx
        }
        if (varX == 0.0 || meanY == 0.0) return null
        return (cov / varX) / meanY * 100.0
    }
}
