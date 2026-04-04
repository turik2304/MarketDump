package com.marketdump.santiment.metric

import com.marketdump.santiment.client.SantimentDataPoint
import kotlin.math.sqrt

internal data class MetricStatistics(
    val mean: Double,
    val stdDev: Double,
    val sigmaDeviation: Double,
)

internal class StatisticsCalculator {

    fun calculate(dataPoints: List<SantimentDataPoint>, currentValue: Double): MetricStatistics? {
        if (dataPoints.size < 3) return null

        val values = dataPoints.map { it.value }
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        val stdDev = sqrt(variance)

        if (stdDev == 0.0) return MetricStatistics(mean, 0.0, 0.0)

        val sigma = (currentValue - mean) / stdDev
        return MetricStatistics(mean, stdDev, sigma)
    }

    fun isAnomaly(stats: MetricStatistics, threshold: Double = 2.0): Boolean =
        kotlin.math.abs(stats.sigmaDeviation) >= threshold

    fun isTrendingUp(recent: List<SantimentDataPoint>, lookbackShort: Int = 7, lookbackLong: Int = 30): Boolean {
        if (recent.size < lookbackLong) return false
        val shortMa = recent.takeLast(lookbackShort).map { it.value }.average()
        val longMa = recent.takeLast(lookbackLong).map { it.value }.average()
        return shortMa > longMa
    }

    fun isStableOrIncreasing(recent: List<SantimentDataPoint>, lookback: Int = 7): Boolean {
        if (recent.size < lookback) return false
        val last = recent.takeLast(lookback).map { it.value }
        val first = last.first()
        val latest = last.last()
        return latest >= first * 0.9
    }

    fun isDeclining(recent: List<SantimentDataPoint>, days: Int = 3): Boolean {
        if (recent.size < days) return false
        val last = recent.takeLast(days).map { it.value }
        return last.zipWithNext().all { (a, b) -> b <= a }
    }
}
