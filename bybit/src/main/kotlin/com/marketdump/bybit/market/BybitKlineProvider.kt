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
    ): List<MarketEvent.CandleUpdate> {
        val result = restClient.getKlines(
            category = category,
            symbol = symbol,
            interval = interval,
            limit = limit,
        )
        // REST returns newest-first; reverse to oldest→newest. The newest row is the
        // current, still-forming interval, so it is the only one marked unconfirmed.
        val ascending = result.list.asReversed()
        val newestIndex = ascending.lastIndex
        return ascending.mapIndexed { index, row ->
            row.toCandleUpdate(symbol = symbol, interval = interval, confirmed = index != newestIndex)
        }
    }

    private fun List<String>.toCandleUpdate(
        symbol: String,
        interval: String,
        confirmed: Boolean,
    ): MarketEvent.CandleUpdate {
        require(size == KLINE_ROW_FIELDS) {
            "Bybit kline row for $symbol/$interval has $size fields, expected $KLINE_ROW_FIELDS"
        }
        val start = this[0].toLongStrict("start", symbol, interval)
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
