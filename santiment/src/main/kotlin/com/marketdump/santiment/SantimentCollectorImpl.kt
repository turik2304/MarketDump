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

private val logger = KotlinLogging.logger {}
private val UNMAPPED_DEDUP_WINDOW = 1.hours

internal class SantimentCollectorImpl(
    private val signalDetector: CompositeSignalDetector,
    private val tradingUniverse: TradingUniverse,
    private val telemetry: TelemetryEmitter? = null,
) : DataCollector {

    override val source: DataSource = DataSource.SANTIMENT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 256)
    private var scope: CoroutineScope? = null
    private var poller: MetricPoller? = null

    private val lastUnmappedEventAt: ConcurrentHashMap<String, Instant> = ConcurrentHashMap()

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

    internal suspend fun onMetricsReceived(slug: String, metrics: List<SantimentMetricData>, isStale: Boolean = false) {
        val tradingSymbol = resolveTradingSymbol(slug) ?: return

        for (metric in metrics) {
            val event = metricToEvent(slug, tradingSymbol, metric, isStale)
            if (event != null) {
                _events.emit(event)
            }
        }

        val metricsMap = metrics.associateBy { "${it.metric}_$slug" }
        val signals = signalDetector.detect(slug, metricsMap)

        for (signal in signals) {
            val event = signalToEvent(signal, tradingSymbol)
            _events.emit(event)
            logger.info { "Signal emitted: ${signal.signalType} for $tradingSymbol (slug=${signal.slug}, ${signal.direction}, conf=${signal.confidence})" }
        }
    }

    private fun resolveTradingSymbol(slug: String): String? {
        val tradingSymbol = tradingUniverse.bySantimentSlug(slug)?.tradingSymbol
        if (tradingSymbol == null) {
            emitUnmapped(slug)
        }
        return tradingSymbol
    }

    private fun emitUnmapped(slug: String) {
        val now = Clock.System.now()
        val last = lastUnmappedEventAt[slug]
        if (last != null && now - last < UNMAPPED_DEDUP_WINDOW) return
        lastUnmappedEventAt[slug] = now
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
