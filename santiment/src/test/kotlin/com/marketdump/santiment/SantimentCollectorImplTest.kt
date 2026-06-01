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
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class SantimentCollectorImplTest {

    private class FakeTradingUniverse(private val assets: List<TrackedAsset>) : TradingUniverse {
        override fun activeAssets(): List<TrackedAsset> = assets
    }

    private fun collector(
        telemetry: TelemetryEmitter? = null,
        universe: TradingUniverse = StaticTradingUniverse,
        now: () -> Instant = { Clock.System.now() },
    ): SantimentCollectorImpl {
        val detector = CompositeSignalDetector(
            statsCalculator = StatisticsCalculator(),
            calibrationRepo = null,
            config = AppConfig.DEFAULT,
        )
        return SantimentCollectorImpl(detector, universe, telemetry, now = now)
    }

    private fun metricData(metric: String, slug: String, value: Double): SantimentMetricData =
        SantimentMetricData(
            metric = metric,
            slug = slug,
            interval = "1d",
            dataPoints = listOf(SantimentDataPoint(Clock.System.now(), value)),
        )

    private fun seriesMetric(metric: String, interval: String, values: List<Double>): SantimentMetricData {
        val now = Clock.System.now()
        val pts = values.mapIndexed { i, v -> SantimentDataPoint(now - (values.size - i).minutes, v) }
        return SantimentMetricData(metric = metric, slug = "bitcoin", interval = interval, dataPoints = pts)
    }

    private fun isSignal(e: MarketEvent, type: String): Boolean =
        e is MarketEvent.OnChainMetric && e.metadata[SignalMetadataKeys.SIGNAL_TYPE] == type

    private val hourlyMs = 1.hours.inWholeMilliseconds
    private val fourHourlyMs = 4.hours.inWholeMilliseconds

    // DERIVATIVE_SQUEEZE inputs: negative funding anomaly, OI trending up, balance declining.
    private fun negFundingSeries() = (0 until 29).map { 0.0001 } + listOf(-0.005)
    private fun oiUpSeries() = (0 until 30).map { 100.0 + it }
    private fun balanceDownSeries() = (0 until 30).map { 1000.0 - it * 0.5 }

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

    @Test
    fun `cross-frequency derivative squeeze fires only after hourly and four-hourly batches merge`() = runTest {
        val collector = collector()
        val events = mutableListOf<MarketEvent>()
        val job = launch { collector.events().collect { events.add(it) } }
        testScheduler.runCurrent()

        // FOUR_HOURLY batch: exchange_balance only — DERIVATIVE_SQUEEZE deps incomplete.
        collector.onMetricsReceived(
            "bitcoin",
            listOf(seriesMetric("exchange_balance", "1d", balanceDownSeries())),
            false,
            fourHourlyMs,
        )
        testScheduler.runCurrent()
        assertTrue(events.none { isSignal(it, "DERIVATIVE_SQUEEZE") }, "must not fire before funding/OI arrive")

        // HOURLY batch: funding + open interest — merged snapshot now spans both frequencies.
        collector.onMetricsReceived(
            "bitcoin",
            listOf(
                seriesMetric("total_funding_rates_aggregated_per_asset", "5m", negFundingSeries()),
                seriesMetric("total_open_interest", "5m", oiUpSeries()),
            ),
            false,
            hourlyMs,
        )
        testScheduler.runCurrent()

        assertTrue(events.any { isSignal(it, "DERIVATIVE_SQUEEZE") }, "fires once cross-frequency snapshot is complete")
        job.cancel()
    }

    @Test
    fun `metric aged beyond its cadence window is excluded from detection`() = runTest {
        val base = Clock.System.now()
        var nowTs = base
        val collector = collector(now = { nowTs })
        val events = mutableListOf<MarketEvent>()
        val job = launch { collector.events().collect { events.add(it) } }
        testScheduler.runCurrent()

        // T0: funding + OI at hourly cadence.
        collector.onMetricsReceived(
            "bitcoin",
            listOf(
                seriesMetric("total_funding_rates_aggregated_per_asset", "5m", negFundingSeries()),
                seriesMetric("total_open_interest", "5m", oiUpSeries()),
            ),
            false,
            hourlyMs,
        )
        testScheduler.runCurrent()

        // Advance past hourly cadence × 2 → funding/OI are now stale.
        nowTs = base + 3.hours

        collector.onMetricsReceived(
            "bitcoin",
            listOf(seriesMetric("exchange_balance", "1d", balanceDownSeries())),
            false,
            fourHourlyMs,
        )
        testScheduler.runCurrent()

        assertTrue(events.none { isSignal(it, "DERIVATIVE_SQUEEZE") }, "stale funding/OI excluded → no signal")
        job.cancel()
    }
}
