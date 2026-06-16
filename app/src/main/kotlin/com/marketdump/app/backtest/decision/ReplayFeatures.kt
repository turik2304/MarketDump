package com.marketdump.app.backtest.decision

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Reconstructs the ENTRY-TIME feature vector for a [ReplayCase], lookahead-safe, from PUBLIC klines + the
 * cycle's provider votes. The CI/ER math is a verbatim port of `scripts/erchop_precheck.py` so the harness
 * reproduces that one-off pre-check (the parity sanity-gate). Depends only on a [KlineProvider] — no
 * AppConfig, no DB — so it is fully unit-testable with a fake provider.
 */
internal class ReplayFeatures(private val klineProvider: KlineProvider) {

    /**
     * Build the feature set for one case. Kline features (CI/ER/vol) are computed on candles whose CLOSE is
     * at-or-before `entryTimeMs - 60s` (the availability buffer from the Python pre-check — parity, and
     * no look-ahead). Vote features use only [votes] + the taken [direction]/[consensusScore].
     */
    suspend fun reconstruct(
        symbol: String,
        entryTimeMs: Long,
        direction: SignalDirection,
        consensusScore: Double,
        votes: ProviderVotes,
    ): ReplayFeatureSet {
        val oneH = usableKlines(symbol, "60", entryTimeMs)
        val fourH = usableKlines(symbol, "240", entryTimeMs)

        val agreeing = votes.rows.filter { directionOf(it.signalDirection) == direction }
        val confs = agreeing.map { it.signalConfidence ?: it.confidenceScore }
        val avgConf = if (confs.isEmpty()) null else confs.average()

        val values = LinkedHashMap<FeatureKey, Double?>()
        values[FeatureKey.CONSENSUS_SCORE] = consensusScore
        values[FeatureKey.AGREEING_PROVIDERS] = agreeing.size.toDouble()
        values[FeatureKey.AVG_CONFIDENCE] = avgConf
        values[FeatureKey.CI_1H] = choppiness(oneH, CI_PERIOD)
        values[FeatureKey.ER_1H] = efficiencyRatio(oneH, ER_PERIOD)
        values[FeatureKey.CI_4H] = choppiness(fourH, CI_PERIOD)
        values[FeatureKey.ER_4H] = efficiencyRatio(fourH, ER_PERIOD)
        values[FeatureKey.VOLATILITY_PCT_4H] = volatilityPercent(fourH, VOL_WINDOW)
        values[FeatureKey.TREND_SLOPE_PCT_4H] = trendSlopePercent(fourH, VOL_WINDOW)
        values[FeatureKey.RANGE_PCT_4H] = rangePercent(fourH, VOL_WINDOW)
        return ReplayFeatureSet(values, takenDirection = direction)
    }

    /**
     * The lookahead-safe 4h least-squares slope ([FeatureKey.TREND_SLOPE_PCT_4H]) for one (symbol, entryTime),
     * reusing the IDENTICAL usable-kline window + slope math as [reconstruct]. The candidate-set TREND-ONLY arm
     * needs only this (no taken-direction / vote-set), so this avoids building the full vote-dependent feature
     * set — and guarantees the slope is computed exactly ONE way (never recomputed differently). Null when too
     * few 4h klines.
     */
    suspend fun trendSlope4h(symbol: String, entryTimeMs: Long): Double? =
        trendSlopePercent(usableKlines(symbol, "240", entryTimeMs), VOL_WINDOW)

    /** Fetch the candles ending at entry; keep CONFIRMED ones whose close is <= entry - 60s; OLDEST→NEWEST. */
    private suspend fun usableKlines(symbol: String, interval: String, entryTimeMs: Long): List<MarketEvent.CandleUpdate> {
        val intervalMs = intervalMinutes(interval) * 60_000L
        val raw = klineProvider.getKlines(
            symbol = symbol,
            interval = interval,
            limit = FETCH_LIMIT,
            endTimeMs = entryTimeMs,
        )
        return usableAtEntry(raw, intervalMs, entryTimeMs)
    }

    companion object {
        const val CI_PERIOD = 14
        const val ER_PERIOD = 10
        const val VOL_WINDOW = 14
        const val FETCH_LIMIT = 80
        const val AVAILABILITY_BUFFER_MS = 60_000L

        private fun intervalMinutes(code: String): Long = when (code.uppercase()) {
            "D" -> 1_440L
            "W" -> 10_080L
            else -> code.toLongOrNull() ?: 1L
        }

        private fun directionOf(s: String?): SignalDirection? = when (s?.uppercase()) {
            "LONG" -> SignalDirection.LONG
            "SHORT" -> SignalDirection.SHORT
            "NEUTRAL" -> SignalDirection.NEUTRAL
            else -> null
        }

        /**
         * Lookahead-safe candle window: keep CONFIRMED candles whose CLOSE (`open + intervalMs`) is
         * at-or-before `entryTimeMs - 60s`; OLDEST→NEWEST. The 60s buffer + the close-time test together
         * guarantee no candle still forming at (or closing exactly at) the entry can leak in.
         */
        fun usableAtEntry(
            candles: List<MarketEvent.CandleUpdate>,
            intervalMs: Long,
            entryTimeMs: Long,
        ): List<MarketEvent.CandleUpdate> {
            val cut = entryTimeMs - AVAILABILITY_BUFFER_MS
            return candles
                .filter { it.confirmed && it.timestamp.toEpochMilliseconds() + intervalMs <= cut }
                .sortedBy { it.timestamp.toEpochMilliseconds() }
        }

        /**
         * Choppiness Index over the last [n] candles (needs n+1 for the first True Range's prior close).
         * `CI = 100 * log10(sum(TR) / (maxHigh - minLow)) / log10(n)`. Null if too few candles / flat range.
         */
        fun choppiness(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
            if (candles.size < n + 1) return null
            var sumTr = 0.0
            for (i in candles.size - n until candles.size) {
                val c = candles[i]
                val prev = candles[i - 1]
                sumTr += maxOf(c.high - c.low, abs(c.high - prev.close), abs(c.low - prev.close))
            }
            val window = candles.subList(candles.size - n, candles.size)
            val hi = window.maxOf { it.high }
            val lo = window.minOf { it.low }
            if (hi <= lo || sumTr <= 0.0) return null
            return 100.0 * log10(sumTr / (hi - lo)) / log10(n.toDouble())
        }

        /**
         * Kaufman Efficiency Ratio over the last [n] closes: `|close_t - close_{t-n}| / sum |Δclose|`.
         * Null if too few candles / zero path length.
         */
        fun efficiencyRatio(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
            if (candles.size < n + 1) return null
            val closes = candles.subList(candles.size - (n + 1), candles.size).map { it.close }
            val direction = abs(closes.last() - closes.first())
            var vol = 0.0
            for (i in 1 until closes.size) vol += abs(closes[i] - closes[i - 1])
            if (vol == 0.0) return null
            return direction / vol
        }

        /** Stdev of close-to-close percent returns over the last [n] candles. Null if too few candles. */
        fun volatilityPercent(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
            if (candles.size < n + 1) return null
            val closes = candles.subList(candles.size - (n + 1), candles.size).map { it.close }
            val rets = ArrayList<Double>(n)
            for (i in 1 until closes.size) {
                if (closes[i - 1] == 0.0) return null
                rets += (closes[i] - closes[i - 1]) / closes[i - 1] * 100.0
            }
            val mean = rets.average()
            val variance = rets.sumOf { (it - mean) * (it - mean) } / rets.size
            return sqrt(variance)
        }

        /** Least-squares slope of closes per candle, as percent of mean close, over the last [n] candles. */
        fun trendSlopePercent(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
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

        /** (maxHigh − minLow) / minLow as percent, over the last [n] candles. */
        fun rangePercent(candles: List<MarketEvent.CandleUpdate>, n: Int): Double? {
            if (candles.size < n) return null
            val window = candles.subList(candles.size - n, candles.size)
            val hi = window.maxOf { it.high }
            val lo = window.minOf { it.low }
            if (lo <= 0.0) return null
            return (hi - lo) / lo * 100.0
        }
    }
}
