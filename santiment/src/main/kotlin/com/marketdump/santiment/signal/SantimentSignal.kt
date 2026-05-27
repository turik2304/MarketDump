package com.marketdump.santiment.signal

import com.marketdump.core.model.MarketRegime
import com.marketdump.core.model.SignalDirection
import kotlin.time.Instant

internal data class SantimentSignal(
    val id: String,
    val timestamp: Instant,
    val slug: String,
    val signalType: String,
    val direction: SignalDirection,
    val confidence: Double,
    val triggeringMetrics: List<MetricSnapshot>,
    val description: String,
    val marketRegime: MarketRegime = MarketRegime.UNKNOWN,
    val calibrationVersion: String = "",
)

internal data class MetricSnapshot(
    val metric: String,
    val currentValue: Double,
    val mean30d: Double,
    val stdDev30d: Double,
    val sigmaDeviation: Double,
)

internal object SignalTypes {
    const val WHALE_ACCUMULATION = "WHALE_ACCUMULATION"
    const val DISTRIBUTION_EXIT = "DISTRIBUTION_EXIT"
    const val FOMO_TOP = "FOMO_TOP"
    const val CAPITULATION_BOTTOM = "CAPITULATION_BOTTOM"
    const val DERIVATIVE_SQUEEZE = "DERIVATIVE_SQUEEZE"
    const val HEALTHY_TREND = "HEALTHY_TREND"
    const val ANOMALY = "ANOMALY"
}

internal object SignalMetadataKeys {
    const val SIGNAL_TYPE = "signalType"
    const val DIRECTION = "direction"
    const val CONFIDENCE = "confidence"
    const val MARKET_REGIME = "marketRegime"
    const val CALIBRATION_VERSION = "calibrationVersion"
    const val TRIGGERING_METRICS = "triggeringMetrics"
    const val SANTIMENT_SLUG = "santimentSlug"
}
