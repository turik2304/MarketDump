package com.marketdump.santiment.signal

import com.marketdump.core.api.SignalCalibrationEntry
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.SignalDirection
import com.marketdump.santiment.client.SantimentDataPoint
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.metric.StatisticsCalculator
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class CompositeSignalDetectorTest {

    private lateinit var detector: CompositeSignalDetector
    private val stats = StatisticsCalculator()
    private val slug = "bitcoin"

    @BeforeEach
    fun setup() {
        detector = CompositeSignalDetector(stats, calibrationRepo = null)
    }

    // --- Helper: generate data points with a spike at the end ---

    private fun normalDataWithSpike(
        baseValue: Double,
        spikeValue: Double,
        count: Int = 30,
    ): List<SantimentDataPoint> {
        val now = Clock.System.now()
        return (0 until count).map { i ->
            val value = if (i == count - 1) spikeValue else baseValue + (i % 3) * 0.01
            SantimentDataPoint(datetime = now - (count - i).days, value = value)
        }
    }

    private fun decliningData(startValue: Double, count: Int = 30): List<SantimentDataPoint> {
        val now = Clock.System.now()
        return (0 until count).map { i ->
            SantimentDataPoint(datetime = now - (count - i).days, value = startValue - i * 0.5)
        }
    }

    private fun trendingUpData(startValue: Double, count: Int = 30): List<SantimentDataPoint> {
        val now = Clock.System.now()
        return (0 until count).map { i ->
            SantimentDataPoint(datetime = now - (count - i).days, value = startValue + i * 1.0)
        }
    }

    private fun stableData(value: Double, count: Int = 30): List<SantimentDataPoint> {
        val now = Clock.System.now()
        return (0 until count).map { i ->
            SantimentDataPoint(datetime = now - (count - i).days, value = value + (i % 2) * 0.001)
        }
    }

    // Funding-scale series with a final spike — normalDataWithSpike's fixed 0.01 noise term
    // swamps funding-magnitude values, so use small proportional noise here.
    private fun fundingSeries(base: Double, last: Double, count: Int = 30): List<SantimentDataPoint> {
        val now = Clock.System.now()
        return (0 until count).map { i ->
            val value = if (i == count - 1) last else base + (i % 3) * (base * 0.05)
            SantimentDataPoint(datetime = now - (count - i).days, value = value)
        }
    }

    private fun metricData(metric: String, points: List<SantimentDataPoint>) =
        SantimentMetricData(metric = metric, slug = slug, interval = "1d", dataPoints = points)

    private fun metricsMap(vararg entries: Pair<String, SantimentMetricData>): Map<String, SantimentMetricData> =
        entries.toMap()

    // --- Rule 1: Whale Accumulation ---

    @Test
    fun `whale accumulation fires on high outflow and whale tx with declining balance`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)

        assertTrue(signals.isNotEmpty(), "Should detect whale accumulation")
        val signal = signals.first { it.signalType == SignalTypes.WHALE_ACCUMULATION }
        assertEquals(SignalDirection.LONG, signal.direction)
        assertEquals(0.85, signal.confidence)
    }

    @Test
    fun `whale accumulation with partial conditions uses lower confidence`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", trendingUpData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)

        assertTrue(signals.isNotEmpty())
        val signal = signals.first { it.signalType == SignalTypes.WHALE_ACCUMULATION }
        assertEquals(0.70, signal.confidence)
    }

    @Test
    fun `whale accumulation does not fire when outflow is normal`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", stableData(100.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)
        assertTrue(signals.none { it.signalType == SignalTypes.WHALE_ACCUMULATION })
    }

    // --- Rule 2: Distribution Exit ---

    @Test
    fun `distribution exit fires on high inflow and age consumed with high mvrv`() = runTest {
        val metrics = metricsMap(
            "exchange_inflow_$slug" to metricData("exchange_inflow", normalDataWithSpike(100.0, 500.0)),
            "age_consumed_$slug" to metricData("age_consumed", normalDataWithSpike(1000.0, 10000.0)),
            "mvrv_usd_$slug" to metricData("mvrv_usd", stableData(3.0)),
        )

        val signals = detector.detect(slug, metrics)

        assertTrue(signals.isNotEmpty())
        val signal = signals.first { it.signalType == SignalTypes.DISTRIBUTION_EXIT }
        assertEquals(SignalDirection.SHORT, signal.direction)
        assertEquals(0.85, signal.confidence)
    }

    // --- Rule 3: FOMO Top ---

    @Test
    fun `fomo top fires when all conditions met`() = runTest {
        val metrics = metricsMap(
            "social_volume_total_$slug" to metricData("social_volume_total", normalDataWithSpike(1000.0, 10000.0)),
            "sentiment_weighted_total_$slug" to metricData("sentiment_weighted_total", stableData(0.9)),
            "total_funding_rates_aggregated_per_asset_$slug" to metricData("total_funding_rates_aggregated_per_asset", fundingSeries(0.0001, 0.005)),
            "mvrv_usd_$slug" to metricData("mvrv_usd", stableData(2.5)),
        )

        val signals = detector.detect(slug, metrics)

        assertTrue(signals.isNotEmpty())
        val signal = signals.first { it.signalType == SignalTypes.FOMO_TOP }
        assertEquals(SignalDirection.SHORT, signal.direction)
        assertEquals(0.70, signal.confidence)
    }

    @Test
    fun `fomo top does NOT fire when funding spikes negative (sign guard)`() = runTest {
        val metrics = metricsMap(
            "social_volume_total_$slug" to metricData("social_volume_total", normalDataWithSpike(1000.0, 10000.0)),
            "sentiment_weighted_total_$slug" to metricData("sentiment_weighted_total", stableData(0.9)),
            "total_funding_rates_aggregated_per_asset_$slug" to metricData("total_funding_rates_aggregated_per_asset", fundingSeries(0.0001, -0.005)),
            "mvrv_usd_$slug" to metricData("mvrv_usd", stableData(2.5)),
        )

        val signals = detector.detect(slug, metrics)
        assertTrue(signals.none { it.signalType == SignalTypes.FOMO_TOP }, "negative funding must not trigger an overheated-longs signal")
    }

    // --- Rule 5: Derivative Squeeze ---

    @Test
    fun `derivative squeeze fires on negative funding anomaly with OI up and balance declining`() = runTest {
        val metrics = metricsMap(
            "total_funding_rates_aggregated_per_asset_$slug" to metricData("total_funding_rates_aggregated_per_asset", fundingSeries(0.0001, -0.005)),
            "total_open_interest_$slug" to metricData("total_open_interest", trendingUpData(100.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)
        val signal = signals.first { it.signalType == SignalTypes.DERIVATIVE_SQUEEZE }
        assertEquals(SignalDirection.LONG, signal.direction)
    }

    @Test
    fun `derivative squeeze does NOT fire when funding is positive (sign guard)`() = runTest {
        val metrics = metricsMap(
            "total_funding_rates_aggregated_per_asset_$slug" to metricData("total_funding_rates_aggregated_per_asset", fundingSeries(0.0001, 0.005)),
            "total_open_interest_$slug" to metricData("total_open_interest", trendingUpData(100.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)
        assertTrue(signals.none { it.signalType == SignalTypes.DERIVATIVE_SQUEEZE }, "positive funding must not trigger a short-squeeze signal")
    }

    // --- Missing metrics ---

    @Test
    fun `returns empty when required metrics are missing`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
        )

        val signals = detector.detect(slug, metrics)
        assertTrue(signals.isEmpty(), "Should not fire any signal with incomplete metrics")
    }

    // --- Deduplication ---

    @Test
    fun `deduplication prevents same signal within 1 hour`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val first = detector.detect(slug, metrics)
        assertTrue(first.isNotEmpty(), "First detection should fire")

        val second = detector.detect(slug, metrics)
        assertTrue(second.none { it.signalType == SignalTypes.WHALE_ACCUMULATION }, "Second detection within dedup window should not fire")
    }

    // --- Calibration ---

    @Test
    fun `uses calibrated confidence when enough samples exist`() = runTest {
        val repo = InMemoryCalibrationRepo(
            listOf(
                SignalCalibrationEntry(
                    signalType = SignalTypes.WHALE_ACCUMULATION,
                    baseConfidence = 0.85,
                    adjustedConfidence = 0.92,
                    hitRate = 0.75,
                    sampleCount = 100,
                    lastUpdatedAt = Clock.System.now(),
                )
            )
        )
        val calibratedDetector = CompositeSignalDetector(stats, repo, AppConfig.DEFAULT)
        calibratedDetector.loadCalibration()

        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = calibratedDetector.detect(slug, metrics)
        assertTrue(signals.isNotEmpty())
        assertEquals(0.92, signals.first { it.signalType == SignalTypes.WHALE_ACCUMULATION }.confidence)
    }

    @Test
    fun `uses base confidence when sample count below threshold`() = runTest {
        val repo = InMemoryCalibrationRepo(
            listOf(
                SignalCalibrationEntry(
                    signalType = SignalTypes.WHALE_ACCUMULATION,
                    baseConfidence = 0.85,
                    adjustedConfidence = 0.92,
                    hitRate = 0.75,
                    sampleCount = 10,
                    lastUpdatedAt = Clock.System.now(),
                )
            )
        )
        val calibratedDetector = CompositeSignalDetector(stats, repo, AppConfig.DEFAULT)
        calibratedDetector.loadCalibration()

        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = calibratedDetector.detect(slug, metrics)
        assertTrue(signals.isNotEmpty())
        assertEquals(0.85, signals.first { it.signalType == SignalTypes.WHALE_ACCUMULATION }.confidence)
    }

    @Test
    fun `uses default confidence when no calibration repo`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)
        assertTrue(signals.isNotEmpty())
        assertEquals(0.85, signals.first { it.signalType == SignalTypes.WHALE_ACCUMULATION }.confidence)
    }

    // --- Signal metadata ---

    @Test
    fun `signal contains correct metadata fields`() = runTest {
        val metrics = metricsMap(
            "exchange_outflow_$slug" to metricData("exchange_outflow", normalDataWithSpike(100.0, 500.0)),
            "whale_transaction_count_100k_usd_to_inf_$slug" to metricData("whale_transaction_count_100k_usd_to_inf", normalDataWithSpike(10.0, 40.0)),
            "exchange_balance_$slug" to metricData("exchange_balance", decliningData(1000.0)),
        )

        val signals = detector.detect(slug, metrics)
        val signal = signals.first()

        assertTrue(signal.id.startsWith("sant_"))
        assertEquals(slug, signal.slug)
        assertEquals(SignalTypes.WHALE_ACCUMULATION, signal.signalType)
        assertEquals("default", signal.calibrationVersion)
        assertTrue(signal.triggeringMetrics.isNotEmpty())
    }
}

private class InMemoryCalibrationRepo(
    private val entries: List<SignalCalibrationEntry>,
) : SignalCalibrationRepository {
    override suspend fun save(entry: SignalCalibrationEntry) {}
    override suspend fun findBySignalType(signalType: String) = entries.find { it.signalType == signalType }
    override suspend fun findAll() = entries
}
