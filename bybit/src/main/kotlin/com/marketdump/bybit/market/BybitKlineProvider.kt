package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlin.time.Instant

/**
 * [KlineProvider] backed by Bybit's `/v5/market/kline` REST endpoint.
 *
 * Bybit returns each candle as a string array `[start, open, high, low, close,
 * volume, turnover]` in REVERSE-chronological order (newest first). We validate
 * the row length and parse strictly — a malformed row THROWS rather than coercing
 * to zero, consistent with the fail-fast Bybit DTO contract; the caller degrades
 * per-symbol. Candles are returned OLDEST→NEWEST per the [KlineProvider] contract.
 *
 * (Contrast the WebSocket [PublicEventMapper], which uses zero-fallback on a live
 * push it doesn't want to drop. Here a bad row should surface schema drift, not
 * feed a zero-priced candle into analysis.)
 */
internal class BybitKlineProvider(
    private val restClient: BybitRestClient,
) : KlineProvider {

    override suspend fun getKlines(
        symbol: String,
        interval: String,
        limit: Int,
        category: String,
        startTimeMs: Long?,
        endTimeMs: Long?,
    ): List<MarketEvent.CandleUpdate> {
        val (result, serverTimeMs) = restClient.getKlines(
            category = category,
            symbol = symbol,
            interval = interval,
            limit = limit,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
        )
        // REST returns newest-first; reverse to oldest→newest. A candle is CONFIRMED once it has fully
        // closed — i.e. its end (start + interval) is at or before the EXCHANGE's response time. Using
        // Bybit's own clock (the envelope `time`) rather than the host clock keeps a still-forming candle
        // unconfirmed even when the host clock is skewed a few seconds across an interval boundary.
        // Confirmation is independent of [endTimeMs], which only bounds WHICH candles are returned.
        val intervalMs = intervalDurationMs(interval)
        return result.list.asReversed().map { row ->
            row.toCandleUpdate(symbol = symbol, interval = interval, intervalMs = intervalMs, referenceMs = serverTimeMs)
        }
    }

    /**
     * Interval code → exact duration in ms: minute codes "1".."720", "D" (1d), "W" (7d). Returns null for
     * anything else — notably "M" (calendar months are variable-length, not a fixed 30d), so we never
     * approximate a monthly close. A null duration fails CLOSED below (treated as unconfirmed).
     */
    private fun intervalDurationMs(interval: String): Long? = when (interval.uppercase()) {
        "D" -> 86_400_000L
        "W" -> 604_800_000L
        else -> interval.toLongOrNull()?.times(60_000L)
    }

    private fun List<String>.toCandleUpdate(
        symbol: String,
        interval: String,
        intervalMs: Long?,
        referenceMs: Long,
    ): MarketEvent.CandleUpdate {
        require(size == KLINE_ROW_FIELDS) {
            "Bybit kline row for $symbol/$interval has $size fields, expected $KLINE_ROW_FIELDS"
        }
        val start = this[0].toLongStrict("start", symbol, interval)
        // Closed iff the candle's end (start + interval) is at or before the reference instant. With an
        // unknown interval (e.g. "M") we cannot compute the close, so fail CLOSED — treat it as not yet
        // confirmed rather than risk feeding a still-forming candle into ATR/backtest as if complete.
        val confirmed = if (intervalMs != null) start + intervalMs <= referenceMs else false
        return MarketEvent.CandleUpdate(
            id = "bybit_kline_${symbol}_${interval}_$start",
            timestamp = Instant.fromEpochMilliseconds(start),
            source = DataSource.BYBIT,
            symbol = symbol,
            interval = interval,
            open = this[1].toDoubleStrict("open", symbol, interval),
            high = this[2].toDoubleStrict("high", symbol, interval),
            low = this[3].toDoubleStrict("low", symbol, interval),
            close = this[4].toDoubleStrict("close", symbol, interval),
            volume = this[5].toDoubleStrict("volume", symbol, interval),
            confirmed = confirmed,
        )
    }

    private fun String.toDoubleStrict(field: String, symbol: String, interval: String): Double =
        toDoubleOrNull() ?: error("Bybit kline $field='$this' is not a Double for $symbol/$interval")

    private fun String.toLongStrict(field: String, symbol: String, interval: String): Long =
        toLongOrNull() ?: error("Bybit kline $field='$this' is not a Long for $symbol/$interval")

    private companion object {
        // Row shape: [start, open, high, low, close, volume, turnover].
        const val KLINE_ROW_FIELDS = 7
    }
}
