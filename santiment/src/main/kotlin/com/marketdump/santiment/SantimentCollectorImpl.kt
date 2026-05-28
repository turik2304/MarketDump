package com.marketdump.santiment

import com.marketdump.core.api.DataCollector
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.metric.MetricPoller
import com.marketdump.santiment.signal.CompositeSignalDetector
import com.marketdump.santiment.signal.SantimentSignal
import com.marketdump.santiment.signal.SignalMetadataKeys
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val logger = KotlinLogging.logger {}
private val UNMAPPED_DEDUP_WINDOW = 1.hours

// A metric stays eligible for detection for STALE_MULTIPLIER × its poll cadence after the last
// successful poll — long enough to bridge cross-frequency detections, short enough to avoid
// acting on far-stale last-known values.
private const val STALE_MULTIPLIER = 2L

// Coarseness order for collapsing duplicate-interval registrations to one value per metric.
private val INTERVAL_RANK = mapOf("5m" to 0, "1h" to 1, "8h" to 2, "1d" to 3, "1w" to 4)

internal class SantimentCollectorImpl(
    private val signalDetector: CompositeSignalDetector,
    private val tradingUniverse: TradingUniverse,
    private val telemetry: TelemetryEmitter? = null,
    private val now: () -> Instant = { Clock.System.now() },
) : DataCollector {

    override val source: DataSource = DataSource.SANTIMENT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 256)
    private var scope: CoroutineScope? = null
    private var poller: MetricPoller? = null

    private val lastUnmappedEventAt: ConcurrentHashMap<String, Instant> = ConcurrentHashMap()

    // Per-slug snapshot of the latest value of every metric, merged ACROSS polling frequencies so
    // signals whose dependencies span frequencies can be satisfied. Inner map keyed by
    // "metric_slug_interval" so an HOURLY variant never clobbers a FOUR_HOURLY one of the same metric.
    private val snapshot: ConcurrentHashMap<String, MutableMap<String, SnapshotEntry>> = ConcurrentHashMap()
    private val slugMutexes: ConcurrentHashMap<String, Mutex> = ConcurrentHashMap()
    private val detectorMutex = Mutex()

    private data class SnapshotEntry(
        val data: SantimentMetricData,
        val receivedAt: Instant,
        val pollCadenceMs: Long,
    )

    fun attachPoller(metricPoller: MetricPoller) {
        poller = metricPoller
    }

    override suspend fun start() {
        val p = checkNotNull(poller) { "MetricPoller not attached. Call attachPoller() before start()." }
        signalDetector.loadCalibration()
        scope = CoroutineScope(SupervisorJob())
        p.start(scope!!)
        logger.info { "Santiment collector started" }
    }

    override suspend fun stop() {
        poller?.stop()
        scope?.cancel()
        scope = null
        logger.info { "Santiment collector stopped" }
    }

    override fun events(): SharedFlow<MarketEvent> = _events.asSharedFlow()

    internal suspend fun onMetricsReceived(
        slug: String,
        metrics: List<SantimentMetricData>,
        isStale: Boolean = false,
        pollCadenceMs: Long = 0L,
    ) {
        val tradingSymbol = resolveTradingSymbol(slug) ?: return

        for (metric in metrics) {
            val event = metricToEvent(slug, tradingSymbol, metric, isStale)
            if (event != null) {
                _events.emit(event)
            }
        }

        // Stale fallback batches only surface events; they must not refresh the snapshot's
        // receivedAt (old data would look fresh) nor trigger detection off a failed poll.
        if (isStale) return

        // Merge the fresh batch and snapshot a freshness-filtered, interval-collapsed detection
        // map under the per-slug mutex; detect outside it (under a separate detector mutex).
        val detectionMap = slugMutex(slug).withLock {
            val store = snapshot.computeIfAbsent(slug) { mutableMapOf() }
            val receivedAt = now()
            for (metric in metrics) {
                store["${metric.metric}_${slug}_${metric.interval}"] = SnapshotEntry(metric, receivedAt, pollCadenceMs)
            }
            buildDetectionMap(slug, store, now())
        }

        val signals = detectorMutex.withLock { signalDetector.detect(slug, detectionMap) }

        for (signal in signals) {
            val event = signalToEvent(signal, tradingSymbol)
            _events.emit(event)
            logger.info { "Signal emitted: ${signal.signalType} for $tradingSymbol (slug=${signal.slug}, ${signal.direction}, conf=${signal.confidence})" }
        }
    }

    private fun slugMutex(slug: String): Mutex = slugMutexes.computeIfAbsent(slug) { Mutex() }

    /**
     * Collapse the per-slug store (keyed metric+slug+interval) into the detector's expected
     * `"$metric_$slug"` map: drop entries older than their poll cadence × [STALE_MULTIPLIER], and
     * when a metric is registered at multiple intervals pick the COARSEST fresh one — the
     * granularity the signals were designed against (what the FOUR_HOURLY poll delivers today),
     * so currently-working signals don't regress.
     */
    private fun buildDetectionMap(
        slug: String,
        store: Map<String, SnapshotEntry>,
        asOf: Instant,
    ): Map<String, SantimentMetricData> {
        val chosen = mutableMapOf<String, SnapshotEntry>()
        for (entry in store.values) {
            val ageMs = (asOf - entry.receivedAt).inWholeMilliseconds
            if (entry.pollCadenceMs > 0L && ageMs > entry.pollCadenceMs * STALE_MULTIPLIER) continue
            val mapKey = "${entry.data.metric}_$slug"
            val existing = chosen[mapKey]
            if (existing == null || preferred(entry, existing)) {
                chosen[mapKey] = entry
            }
        }
        return chosen.mapValues { it.value.data }
    }

    private fun preferred(candidate: SnapshotEntry, existing: SnapshotEntry): Boolean {
        val cRank = INTERVAL_RANK[candidate.data.interval] ?: -1
        val eRank = INTERVAL_RANK[existing.data.interval] ?: -1
        if (cRank != eRank) return cRank > eRank // coarser interval wins
        return candidate.receivedAt > existing.receivedAt // tie-break: fresher
    }

    private fun resolveTradingSymbol(slug: String): String? {
        val tradingSymbol = tradingUniverse.bySantimentSlug(slug)?.tradingSymbol
        if (tradingSymbol == null) {
            emitUnmapped(slug)
        }
        return tradingSymbol
    }

    private fun emitUnmapped(slug: String) {
        val nowTs = now()
        val last = lastUnmappedEventAt[slug]
        if (last != null && nowTs - last < UNMAPPED_DEDUP_WINDOW) return
        lastUnmappedEventAt[slug] = nowTs
        logger.warn { "Santiment slug '$slug' has no TradingUniverse entry; dropping events for this slug" }
        telemetry?.event(
            eventType = EventType.SANTIMENT_SLUG_UNMAPPED,
            severity = Severity.WARN,
            message = "Santiment slug has no trading-symbol mapping; dropping events",
            attrs = mapOf("slug" to slug),
        )
    }

    private fun metricToEvent(
        slug: String,
        tradingSymbol: String,
        data: SantimentMetricData,
        isStale: Boolean = false,
    ): MarketEvent? {
        val latestPoint = data.dataPoints.lastOrNull() ?: return null
        val metadata = buildMap {
            put(SignalMetadataKeys.SANTIMENT_SLUG, slug)
            if (isStale) put("stale", "true")
        }

        return MarketEvent.OnChainMetric(
            id = "sant_${data.metric}_${slug}_${latestPoint.datetime.toEpochMilliseconds()}",
            timestamp = latestPoint.datetime,
            source = DataSource.SANTIMENT,
            symbol = tradingSymbol,
            metricName = data.metric,
            value = latestPoint.value,
            metadata = metadata,
        )
    }

    private fun signalToEvent(signal: SantimentSignal, tradingSymbol: String): MarketEvent.OnChainMetric =
        MarketEvent.OnChainMetric(
            id = signal.id,
            timestamp = signal.timestamp,
            source = DataSource.SANTIMENT,
            symbol = tradingSymbol,
            metricName = signal.signalType,
            value = signal.confidence,
            metadata = mapOf(
                SignalMetadataKeys.SIGNAL_TYPE to signal.signalType,
                SignalMetadataKeys.DIRECTION to signal.direction.name,
                SignalMetadataKeys.CONFIDENCE to signal.confidence.toString(),
                SignalMetadataKeys.MARKET_REGIME to signal.marketRegime.name,
                SignalMetadataKeys.CALIBRATION_VERSION to signal.calibrationVersion,
                SignalMetadataKeys.TRIGGERING_METRICS to signal.triggeringMetrics.joinToString(";") { it.metric },
                SignalMetadataKeys.SANTIMENT_SLUG to signal.slug,
            ),
        )
}
