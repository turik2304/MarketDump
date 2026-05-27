package com.marketdump.santiment

import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.TrackedAsset
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import com.marketdump.santiment.client.SantimentDataPoint
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.metric.StatisticsCalculator
import com.marketdump.santiment.signal.CompositeSignalDetector
import com.marketdump.santiment.signal.SignalMetadataKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

class SantimentCollectorImplTest {

    private class FakeTradingUniverse(private val assets: List<TrackedAsset>) : TradingUniverse {
        override fun activeAssets(): List<TrackedAsset> = assets
    }

    private fun collector(
        telemetry: TelemetryEmitter? = null,
        universe: TradingUniverse = StaticTradingUniverse,
    ): SantimentCollectorImpl {
        val detector = CompositeSignalDetector(
            statsCalculator = StatisticsCalculator(),
            calibrationRepo = null,
            config = AppConfig.DEFAULT,
        )
        return SantimentCollectorImpl(detector, universe, telemetry)
    }

    private fun metricData(metric: String, slug: String, value: Double): SantimentMetricData =
        SantimentMetricData(
            metric = metric,
            slug = slug,
            interval = "1d",
            dataPoints = listOf(SantimentDataPoint(Clock.System.now(), value)),
        )

    @Test
    fun `metric event uses trading symbol and preserves santiment slug in metadata`() = runTest {
        val collector = collector()
        val captured = CompletableDeferred<MarketEvent>()
        val collectorJob = launch { captured.complete(collector.events().first()) }
        // Give the launched collector a chance to subscribe before we emit.
        testScheduler.runCurrent()

        collector.onMetricsReceived("bitcoin", listOf(metricData("daily_active_addresses", "bitcoin", 12345.0)))

        val event = captured.await() as MarketEvent.OnChainMetric
        collectorJob.cancel()
        assertEquals("BTCUSDT", event.symbol)
        assertEquals("daily_active_addresses", event.metricName)
        assertEquals("bitcoin", event.metadata[SignalMetadataKeys.SANTIMENT_SLUG])
    }

    @Test
    fun `unmapped slug drops events and emits SANTIMENT_SLUG_UNMAPPED telemetry once per hour`() = runTest {
        val captured = mutableListOf<Triple<String, Severity, Map<String, String>>>()
        val telemetry = object : TelemetryEmitter {
            override fun event(
                eventType: String,
                severity: Severity,
                message: String,
                attrs: Map<String, String>,
                throwable: Throwable?,
                sampleRate: Int,
            ) {
                captured.add(Triple(eventType, severity, attrs))
            }
        }
        val collector = collector(telemetry)

        // First call with unknown slug — emits the unmapped event
        collector.onMetricsReceived("unknown-token", listOf(metricData("dev_activity", "unknown-token", 1.0)))
        // Immediate second call — deduped
        collector.onMetricsReceived("unknown-token", listOf(metricData("dev_activity", "unknown-token", 2.0)))

        assertEquals(1, captured.size)
        val (eventType, severity, attrs) = captured.single()
        assertEquals(EventType.SANTIMENT_SLUG_UNMAPPED, eventType)
        assertEquals(Severity.WARN, severity)
        assertEquals("unknown-token", attrs["slug"])
    }

    @Test
    fun `null telemetry does not crash when slug is unmapped`() = runTest {
        val collector = collector(telemetry = null)
        collector.onMetricsReceived("unknown-token", listOf(metricData("dev_activity", "unknown-token", 1.0)))
        // No exception — that's the assertion.
    }
}
