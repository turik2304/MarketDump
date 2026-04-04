package com.marketdump.bybit.execution

import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

/**
 * Generates deterministic order link IDs for Bybit order tracking.
 *
 * Format: `md-{YYYYMMDDHH}-{symbol}-{action}-{seq}`
 * Example: `md-2026040414-btc-open-001`
 *
 * Sequence resets hourly. Thread-safe via [@Synchronized].
 * Used for: order reconciliation, debugging, and idempotency checks.
 */
internal object OrderLinkIdFactory {

    private val hourlySeq = AtomicInteger(0)
    private var currentHourKey = ""
    private val formatter = DateTimeFormatter.ofPattern("yyyyMMddHH")

    @Synchronized
    fun generate(symbol: String, action: String): String {
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val hourKey = now.format(formatter)

        if (hourKey != currentHourKey) {
            currentHourKey = hourKey
            hourlySeq.set(0)
        }

        val seq = hourlySeq.incrementAndGet()
        val normalizedSymbol = symbol.removeSuffix("USDT").lowercase()
        return "md-$hourKey-$normalizedSymbol-$action-${"%03d".format(seq)}"
    }
}
