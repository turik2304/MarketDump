package com.marketdump.santiment.metric

import com.marketdump.santiment.client.SantimentMetricData
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal enum class CacheFreshness { FRESH, STALE, MISSING }

internal data class CacheResult(
    val data: SantimentMetricData?,
    val freshness: CacheFreshness,
    val ageMs: Long,
)

internal class MetricCache {

    private val entries = mutableMapOf<String, CacheEntry>()

    fun get(key: String): CacheResult {
        val entry = entries[key] ?: return CacheResult(null, CacheFreshness.MISSING, 0)
        val age = Clock.System.now() - entry.storedAt
        val ttl = ttlFor(entry.interval)
        return if (age <= ttl) {
            CacheResult(entry.data, CacheFreshness.FRESH, age.inWholeMilliseconds)
        } else {
            CacheResult(entry.data, CacheFreshness.STALE, age.inWholeMilliseconds)
        }
    }

    fun put(key: String, data: SantimentMetricData, interval: String) {
        entries[key] = CacheEntry(data, interval, Clock.System.now())
    }

    fun evictExpired() {
        val now = Clock.System.now()
        entries.entries.removeIf { (_, entry) ->
            val maxAge = ttlFor(entry.interval) * 3
            now - entry.storedAt > maxAge
        }
    }

    private fun ttlFor(interval: String): Duration = when (interval) {
        "5m" -> 4.minutes
        "1h" -> 55.minutes
        "8h" -> 7.hours
        "1d" -> 23.hours
        "1w" -> 6.days
        else -> 1.hours
    }

    private data class CacheEntry(
        val data: SantimentMetricData,
        val interval: String,
        val storedAt: Instant,
    )
}
