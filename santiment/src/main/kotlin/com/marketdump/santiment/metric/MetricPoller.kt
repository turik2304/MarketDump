package com.marketdump.santiment.metric

import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.model.AssetTier
import com.marketdump.santiment.client.CircuitOpenException
import com.marketdump.santiment.client.MetricQuery
import com.marketdump.santiment.client.SantimentGraphQlClient
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.client.SantimentRateLimitException
import com.marketdump.santiment.client.metricSlugKey
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

internal class MetricPoller(
    private val client: SantimentGraphQlClient,
    private val cache: MetricCache,
    private val tradingUniverse: TradingUniverse,
    private val quotaState: SantimentQuotaState? = null,
    private val now: () -> Instant = { Clock.System.now() },
    private val onMetricsReceived: suspend (slug: String, metrics: List<SantimentMetricData>, isStale: Boolean, pollCadenceMs: Long) -> Unit,
) {
    private val jobs = mutableListOf<Job>()

    fun start(scope: CoroutineScope) {
        PollingFrequency.entries.forEach { freq ->
            val job = scope.launch {
                logger.info { "Starting poller for frequency: $freq" }
                pollLoop(freq)
            }
            jobs.add(job)
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun pollLoop(frequency: PollingFrequency) {
        // Initial fetch immediately
        pollOnce(frequency)

        while (true) {
            delay(currentIntervalFor(frequency))
            pollOnce(frequency)
        }
    }

    /**
     * Returns the effective sleep interval for [frequency]. When the soft-degrade
     * latch is active, the HOURLY loop sleeps as if it were FOUR_HOURLY — cutting
     * Santiment hourly load by 75%. No reshuffling between job buckets.
     */
    internal fun currentIntervalFor(frequency: PollingFrequency): Long {
        if (frequency == PollingFrequency.HOURLY && quotaState?.snapshot()?.softDegradeActive == true) {
            return PollingFrequency.FOUR_HOURLY.intervalMs
        }
        return frequency.intervalMs
    }

    /**
     * Remaining global cooldown if the client observed a Retry-After that has not elapsed yet.
     * Null when there is no quota state, no Retry-After, or the window has already passed.
     */
    private fun quotaPauseRemaining(): Duration? {
        val snap = quotaState?.snapshot() ?: return null
        val now = now()
        val pauses = buildList {
            // Explicit Retry-After window, measured from when the client observed it.
            val retryAfter = snap.retryAfter
            val observedAt = snap.updatedAt
            if (retryAfter != null && observedAt != null) add(retryAfter - (now - observedAt))
            // Exhausted minute/hour bucket: pause until it resets even without a Retry-After header.
            if (snap.remainingMinute == 0) snap.resetMinute?.let { add(it - now) }
            if (snap.remainingHour == 0) snap.resetHour?.let { add(it - now) }
        }
        return pauses.maxOrNull()?.takeIf { it.isPositive() }
    }

    private suspend fun pollOnce(frequency: PollingFrequency) {
        // Global quota cooldown: when the client observed a Retry-After, every frequency loop
        // pauses until it elapses instead of hammering an exhausted quota (the loop re-delays and
        // retries next cycle). Shared quotaState makes this global across frequencies.
        quotaPauseRemaining()?.let { pause ->
            logger.warn { "Santiment quota cooldown active (~${pause.inWholeSeconds}s remaining); skipping $frequency poll cycle" }
            return
        }
        // Cadence is read at each dispatch point below (not captured once up front): a HOURLY
        // response can flip soft-degrade mid-poll via quota headers, and the freshness TTL must
        // match the interval until the NEXT refresh, which `currentIntervalFor` reflects post-fetch.
        // Known minor edge: an asset fetched BEFORE a mid-cycle soft-degrade flip keeps the pre-flip
        // cadence for that one cycle (self-corrects next cycle; soft-degrade is a monthly latch).
        val metrics = MetricRegistry.metricsByFrequency(frequency)

        val assets = tradingUniverse.activeAssets()
        for ((assetIndex, asset) in assets.withIndex()) {
            val assetMetrics = metrics.filter { !(it.tier2Excluded && asset.tier == AssetTier.TIER_2) }
            if (assetMetrics.isEmpty()) continue

            try {
                val standardMetrics = assetMetrics.filter { !it.isCustomQuery }
                val customMetrics = assetMetrics.filter { it.isCustomQuery }

                val fetchedData = mutableListOf<SantimentMetricData>()

                // Standard batch fetch via getMetric
                if (standardMetrics.isNotEmpty()) {
                    val queries = standardMetrics.map { metric ->
                        MetricQuery(
                            metric = metric.name,
                            slug = asset.santimentSlug,
                            from = fromForInterval(metric.interval),
                            to = "utc_now",
                            interval = metric.interval,
                        )
                    }
                    val results = client.fetchMetricsBatch(queries)
                    for ((key, data) in results) {
                        cache.put(key, data, data.interval, currentIntervalFor(frequency))
                        fetchedData.add(data)
                    }
                }

                // Custom queries (e.g., topHoldersPercentOfTotalSupply)
                val staleCustomData = mutableListOf<SantimentMetricData>()
                for (metric in customMetrics) {
                    try {
                        val data = when (metric.name) {
                            "topHoldersPercentOfTotalSupply" -> client.fetchTopHolders(
                                slug = asset.santimentSlug,
                                from = fromForInterval(metric.interval),
                                to = "utc_now",
                            )
                            else -> continue
                        }
                        val key = "${data.metric}_${data.slug}_${data.interval}"
                        cache.put(key, data, data.interval, currentIntervalFor(frequency))
                        fetchedData.add(data)
                    } catch (e: SantimentRateLimitException) {
                        // Quota errors must bubble up to the outer cycle-abort
                        // handler — never get swallowed as an asset-local failure.
                        throw e
                    } catch (e: Exception) {
                        logger.warn { "Custom query failed for ${metric.name}/${asset.santimentSlug}, using cache: ${e.message}" }
                        val cacheKey = "${metric.name}_${asset.santimentSlug}_${metric.interval}"
                        val cached = cache.get(cacheKey)
                        if (cached.freshness != CacheFreshness.MISSING && cached.data != null) {
                            staleCustomData.add(cached.data)
                        }
                    }
                }

                if (fetchedData.isNotEmpty()) {
                    onMetricsReceived(asset.santimentSlug, fetchedData, false, currentIntervalFor(frequency))
                }
                if (staleCustomData.isNotEmpty()) {
                    onMetricsReceived(asset.santimentSlug, staleCustomData, true, currentIntervalFor(frequency))
                }
            } catch (e: SantimentRateLimitException) {
                // 429 is a global quota signal — burning the remaining assets in this cycle would
                // just push more requests Santiment will reject. Emit stale (last-good) for the
                // current asset AND every asset not yet polled this cycle so the collector keeps
                // evaluating on degraded data instead of going dark, then abort the cycle.
                val remaining = assets.drop(assetIndex)
                logger.warn { "Santiment quota exhausted; emitting stale for ${remaining.size} remaining assets and aborting $frequency poll cycle" }
                for (pending in remaining) {
                    val pendingMetrics = metrics.filter { !(it.tier2Excluded && pending.tier == AssetTier.TIER_2) }
                    if (pendingMetrics.isNotEmpty()) {
                        emitStaleData(pending.santimentSlug, pendingMetrics, currentIntervalFor(frequency))
                    }
                }
                cache.evictExpired()
                return
            } catch (e: CircuitOpenException) {
                logger.warn { "Circuit open for ${asset.santimentSlug}, using cached data: ${e.message}" }
                emitStaleData(asset.santimentSlug, assetMetrics, currentIntervalFor(frequency))
            } catch (e: Exception) {
                logger.error(e) { "Failed to poll metrics for ${asset.santimentSlug} at frequency $frequency, falling back to cache" }
                emitStaleData(asset.santimentSlug, assetMetrics, currentIntervalFor(frequency))
            }
        }

        cache.evictExpired()
    }

    private suspend fun emitStaleData(slug: String, metrics: List<MetricDefinition>, pollCadenceMs: Long) {
        val staleData = mutableListOf<SantimentMetricData>()
        for (metric in metrics) {
            val key = "${metric.name}_${slug}_${metric.interval}"
            val cached = cache.get(key)
            if (cached.freshness != CacheFreshness.MISSING && cached.data != null) {
                staleData.add(cached.data.copy(
                    metric = cached.data.metric,
                    slug = cached.data.slug,
                    interval = cached.data.interval,
                    dataPoints = cached.data.dataPoints,
                ))
            }
        }
        if (staleData.isNotEmpty()) {
            logger.info { "Emitting ${staleData.size} stale metrics for $slug (marked stale)" }
            onMetricsReceived(slug, staleData, true, pollCadenceMs)
        }
    }

    private fun fromForInterval(interval: String): String = when (interval) {
        "5m" -> "utc_now-1d"
        "1h" -> "utc_now-7d"
        "8h" -> "utc_now-7d"
        "1d" -> "utc_now-30d"
        "1w" -> "utc_now-90d"
        else -> "utc_now-7d"
    }
}
