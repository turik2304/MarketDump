package com.marketdump.santiment

import com.marketdump.core.api.DataCollector
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.Sentiment
import com.marketdump.core.model.SignalDirection
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.metric.MetricCategory
import com.marketdump.santiment.metric.MetricPoller
import com.marketdump.santiment.metric.MetricRegistry
import com.marketdump.santiment.signal.CompositeSignalDetector
import com.marketdump.santiment.signal.SantimentSignal
import com.marketdump.santiment.signal.SignalMetadataKeys
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

private val SOCIAL_METRICS = setOf(
    "social_volume_total",
    "social_dominance_total",
)

internal class SantimentCollectorImpl(
    private val signalDetector: CompositeSignalDetector,
) : DataCollector {

    override val source: DataSource = DataSource.SANTIMENT

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 256)
    private var scope: CoroutineScope? = null
    private var poller: MetricPoller? = null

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
        for (metric in metrics) {
            val event = metricToEvent(slug, metric, isStale)
            if (event != null) {
                _events.emit(event)
            }
        }

        val metricsMap = metrics.associateBy { "${it.metric}_$slug" }
        val signals = signalDetector.detect(slug, metricsMap)

        for (signal in signals) {
            val event = signalToEvent(signal)
            _events.emit(event)
            logger.info { "Signal emitted: ${signal.signalType} for ${signal.slug} (${signal.direction}, conf=${signal.confidence})" }
        }
    }

    private fun metricToEvent(slug: String, data: SantimentMetricData, isStale: Boolean = false): MarketEvent? {
        val latestPoint = data.dataPoints.lastOrNull() ?: return null

        // Stale data always emits as OnChainMetric with stale marker
        // (SocialMetric has no metadata field for staleness)
        if (isStale) {
            return MarketEvent.OnChainMetric(
                id = "sant_${data.metric}_${slug}_${latestPoint.datetime.toEpochMilliseconds()}",
                timestamp = latestPoint.datetime,
                source = DataSource.SANTIMENT,
                symbol = slug,
                metricName = data.metric,
                value = latestPoint.value,
                metadata = mapOf("stale" to "true"),
            )
        }

        return if (data.metric in SOCIAL_METRICS) {
            MarketEvent.SocialMetric(
                id = "sant_${data.metric}_${slug}_${latestPoint.datetime.toEpochMilliseconds()}",
                timestamp = latestPoint.datetime,
                source = DataSource.SANTIMENT,
                symbol = slug,
                platform = "santiment_aggregate",
                volume = latestPoint.value.toLong(),
                sentiment = null,
            )
        } else {
            MarketEvent.OnChainMetric(
                id = "sant_${data.metric}_${slug}_${latestPoint.datetime.toEpochMilliseconds()}",
                timestamp = latestPoint.datetime,
                source = DataSource.SANTIMENT,
                symbol = slug,
                metricName = data.metric,
                value = latestPoint.value,
            )
        }
    }

    private fun signalToEvent(signal: SantimentSignal): MarketEvent.OnChainMetric =
        MarketEvent.OnChainMetric(
            id = signal.id,
            timestamp = signal.timestamp,
            source = DataSource.SANTIMENT,
            symbol = signal.slug,
            metricName = signal.signalType,
            value = signal.confidence,
            metadata = mapOf(
                SignalMetadataKeys.SIGNAL_TYPE to signal.signalType,
                SignalMetadataKeys.DIRECTION to signal.direction.name,
                SignalMetadataKeys.CONFIDENCE to signal.confidence.toString(),
                SignalMetadataKeys.MARKET_REGIME to signal.marketRegime.name,
                SignalMetadataKeys.CALIBRATION_VERSION to signal.calibrationVersion,
                SignalMetadataKeys.TRIGGERING_METRICS to signal.triggeringMetrics.joinToString(";") { it.metric },
            ),
        )
}
