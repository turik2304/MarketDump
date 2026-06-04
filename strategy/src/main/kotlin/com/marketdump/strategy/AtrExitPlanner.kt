package com.marketdump.strategy

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisMarketSnapshot
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import kotlin.math.abs
import kotlin.math.max

/**
 * ATR smoothing estimator. [SMA] = simple mean of the last `period` true ranges (production default;
 * byte-identical to the pre-ADR-006 behavior). [WILDER_RMA] = Wilder's running moving average
 * (eval-only, ADR-006 §4.7) — used by the offline parameter sweep, never wired to live config.
 */
enum class AtrEstimator { SMA, WILDER_RMA }

/**
 * Volatility-adaptive exit planner (C.P0).
 *
 * Derives SL/TP from candle ATR instead of the fixed +3% TP / 20% SL geometry. Pure & stateless;
 * the caller (`DecisionEngineImpl`) only consults it when [AppConfig.exitAtrEnabled] is true.
 *
 * - SL distance = clamp(ATR% × [AppConfig.exitAtrStopMultiplier], min, max) of entry.
 * - TP distance = SL distance × [AppConfig.exitRewardRiskRatio] (so reward:risk = the ratio).
 * - Triggers are placed on the correct side of entry per direction.
 *
 * Returns [Result.Unavailable] (not a bad-geometry fallback) when ATR can't be computed; the caller
 * decides whether to NoAction or fall back to fixed exits via [AppConfig.exitAtrFallbackToFixed].
 *
 * Public (not internal) so the `:app` exit backtest evaluates the SAME geometry production trades —
 * the backtest pre-check must measure exactly what enabling the flag would do, not a re-implementation.
 */
class AtrExitPlanner(private val config: AppConfig, private val estimator: AtrEstimator = AtrEstimator.SMA) {

    sealed interface Result {
        data class Plan(
            val stopLossPrice: Double,
            val targetPrice: Double,
            val stopPercent: Double,
            val atrPercent: Double,
            val interval: String,
        ) : Result

        data class Unavailable(val reason: String) : Result
    }

    fun plan(direction: SignalDirection, entryPrice: Double, snapshot: AnalysisMarketSnapshot?): Result {
        if (entryPrice <= 0.0) return Result.Unavailable("entryPrice<=0")
        if (direction != SignalDirection.LONG && direction != SignalDirection.SHORT) {
            return Result.Unavailable("non-directional ($direction)")
        }
        if (snapshot == null) return Result.Unavailable("no marketSnapshot")

        val resolved = resolveAtr(snapshot)
            ?: return Result.Unavailable(
                "no ATR (need >= ${config.exitAtrPeriod + 1} confirmed candles on ${intervalsTried()})"
            )
        val (interval, atr) = resolved

        val atrPercent = atr / entryPrice * 100.0
        val stopPercent = (atrPercent * config.exitAtrStopMultiplier)
            .coerceIn(config.exitMinStopPercent, config.exitMaxStopPercent)
        val stopAbs = entryPrice * stopPercent / 100.0
        val tpAbs = stopAbs * config.exitRewardRiskRatio

        val stopLossPrice: Double
        val targetPrice: Double
        if (direction == SignalDirection.LONG) {
            stopLossPrice = entryPrice - stopAbs
            targetPrice = entryPrice + tpAbs
        } else { // SHORT
            stopLossPrice = entryPrice + stopAbs
            targetPrice = entryPrice - tpAbs
        }

        return Result.Plan(
            stopLossPrice = stopLossPrice,
            targetPrice = targetPrice,
            stopPercent = stopPercent,
            atrPercent = atrPercent,
            interval = interval,
        )
    }

    private fun intervalsTried(): List<String> =
        (listOf(config.exitAtrInterval) + FALLBACK_INTERVALS).distinct()

    /** First interval (preferred, then fallbacks) with enough confirmed candles → (interval, atr); else null. */
    private fun resolveAtr(snapshot: AnalysisMarketSnapshot): Pair<String, Double>? {
        for (interval in intervalsTried()) {
            val confirmed = snapshot.candlesByInterval[interval]?.filter { it.confirmed } ?: continue
            val atr = atrOf(confirmed, config.exitAtrPeriod, estimator) ?: continue
            return interval to atr
        }
        return null
    }

    companion object {
        /** Tried after [AppConfig.exitAtrInterval]: 1h → 4h → 5m → 1m. */
        val FALLBACK_INTERVALS = listOf("60", "240", "5", "1")

        /**
         * ATR over true ranges (candles OLDEST→NEWEST). Requires >= period+1 candles (true range uses
         * the previous candle's close). [estimator] selects the smoothing: [AtrEstimator.SMA] (default)
         * = simple mean of the last [period] true ranges (production behavior, unchanged);
         * [AtrEstimator.WILDER_RMA] = Wilder's RMA seeded with the SMA of the first [period] true ranges
         * then smoothed over the remaining history (uses the full TR series; reduces to SMA when exactly
         * [period] true ranges exist). Returns null when there aren't enough candles or ATR is non-positive.
         */
        fun atrOf(
            candles: List<MarketEvent.CandleUpdate>,
            period: Int,
            estimator: AtrEstimator = AtrEstimator.SMA,
        ): Double? {
            if (period < 1 || candles.size < period + 1) return null
            val trueRanges = ArrayList<Double>(candles.size - 1)
            for (i in 1 until candles.size) {
                val c = candles[i]
                val prevClose = candles[i - 1].close
                trueRanges += max(c.high - c.low, max(abs(c.high - prevClose), abs(c.low - prevClose)))
            }
            if (trueRanges.size < period) return null
            val atr = when (estimator) {
                AtrEstimator.SMA -> trueRanges.takeLast(period).average()
                AtrEstimator.WILDER_RMA -> {
                    var rma = trueRanges.take(period).average()
                    for (i in period until trueRanges.size) {
                        rma = (rma * (period - 1) + trueRanges[i]) / period
                    }
                    rma
                }
            }
            return if (atr > 0.0) atr else null
        }
    }
}
