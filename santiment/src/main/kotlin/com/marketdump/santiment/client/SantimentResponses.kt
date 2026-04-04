package com.marketdump.santiment.client

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
internal data class SantimentDataPoint(
    val datetime: Instant,
    val value: Double,
)

internal data class SantimentMetricData(
    val metric: String,
    val slug: String,
    val interval: String,
    val dataPoints: List<SantimentDataPoint>,
)

internal data class MetricQuery(
    val metric: String,
    val slug: String,
    val from: String,
    val to: String,
    val interval: String,
)

internal fun MetricQuery.metricSlugKey(): String = "${metric}_${slug}_${interval}"
