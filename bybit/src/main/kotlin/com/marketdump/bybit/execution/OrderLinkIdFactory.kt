package com.marketdump.bybit.execution

import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

internal object OrderLinkIdFactory {

    private val hourlySeq = AtomicInteger(0)
    private var currentHourKey = ""
    private val formatter = DateTimeFormatter.ofPattern("yyyyMMddHH")

    fun generate(symbol: String, action: String): String {
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val hourKey = now.format(formatter)

        if (hourKey != currentHourKey) {
            currentHourKey = hourKey
            hourlySeq.set(0)
        }

        val seq = hourlySeq.incrementAndGet()
        val normalizedSymbol = symbol.lowercase().replace("usdt", "")
        return "md-$hourKey-$normalizedSymbol-$action-${"%03d".format(seq)}"
    }
}
