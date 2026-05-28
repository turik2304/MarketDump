package com.marketdump.santiment.metric

import com.marketdump.santiment.client.SantimentMetricData
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal enum class CacheFreshness { FRESH, STALE, MISSING }

internal data class CacheResult(
    val data: SantimentMetricData?,
    val freshness: CacheFreshness,
    val ageMs: Long,
)

internal class MetricCache {

    // Shared by one polling coroutine per PollingFrequency — must be thread-safe.
    private val entries = ConcurrentHashMap<String, CacheEntry>()

    fun get(key: String): CacheResult {
        val entry = entries[key] ?: return CacheResult(null, CacheFreshness.MISSING, 0)
        val age = Clock.System.now() - entry.storedAt
        return if (age <= entry.freshnessTtl) {
            CacheResult(entry.data, CacheFreshness.FRESH, age.inWholeMilliseconds)
        } else {
            CacheResult(entry.data, CacheFreshness.STALE, age.inWholeMilliseconds)
        }
    }

    /**
     * Freshness TTL is the poll cadence (how often the metric is actually refreshed), not the
     * Santiment data interval — a "5m"-granularity metric polled hourly must stay fresh for ~1h,
     * not 5m. Callers pass the poll cadence in ms.
     */
    fun put(key: String, data: SantimentMetricData, interval: String, freshnessTtlMs: Long) {
        entries[key] = CacheEntry(data, interval, Clock.System.now(), freshnessTtlMs.milliseconds)
    }

    fun evictExpired() {
        val now = Clock.System.now()
        entries.entries.removeIf { (_, entry) -> now - entry.storedAt > entry.freshnessTtl * 3 }
    }

    private data class CacheEntry(
        val data: SantimentMetricData,
        val interval: String,
        val storedAt: Instant,
        val freshnessTtl: Duration,
    )
}
