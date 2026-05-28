package com.marketdump.santiment.signal

import com.marketdump.core.api.SignalCalibrationEntry
import com.marketdump.core.api.SignalCalibrationRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.SignalDirection
import com.marketdump.santiment.client.SantimentMetricData
import com.marketdump.santiment.metric.MetricRegistry
import com.marketdump.santiment.metric.StatisticsCalculator
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}
private val DEDUP_WINDOW = 1.hours
private const val FUNDING_SIGMA = 2.0

internal class CompositeSignalDetector(
    private val statsCalculator: StatisticsCalculator,
    private val calibrationRepo: SignalCalibrationRepository?,
    private val config: AppConfig = AppConfig.DEFAULT,
) {
    private val lastSignalTime = mutableMapOf<String, Instant>()
    private var calibrationCache: Map<String, SignalCalibrationEntry> = emptyMap()

    suspend fun loadCalibration() {
        calibrationCache = calibrationRepo?.findAll()?.associateBy { it.signalType } ?: emptyMap()
    }

    suspend fun detect(
        slug: String,
        metrics: Map<String, SantimentMetricData>,
    ): List<SantimentSignal> {
        val signals = mutableListOf<SantimentSignal>()
        val now = Clock.System.now()

        val availableMetrics = metrics.keys

        checkWhaleAccumulation(slug, metrics, availableMetrics, now)?.let { signals.add(it) }
        checkDistributionExit(slug, metrics, availableMetrics, now)?.let { signals.add(it) }
        checkFomoTop(slug, metrics, availableMetrics, now)?.let { signals.add(it) }
        checkCapitulationBottom(slug, metrics, availableMetrics, now)?.let { signals.add(it) }
        checkDerivativeSqueeze(slug, metrics, availableMetrics, now)?.let { signals.add(it) }
        checkHealthyTrend(slug, metrics, availableMetrics, now)?.let { signals.add(it) }

        return signals
    }

    private fun checkWhaleAccumulation(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.WHALE_ACCUMULATION, available, slug)) return null
        if (isDeduplicated(SignalTypes.WHALE_ACCUMULATION, slug, now)) return null

        val outflow = metrics["exchange_outflow_$slug"] ?: return null
        val whaleTx = metrics["whale_transaction_count_100k_usd_to_inf_$slug"] ?: return null
        val balance = metrics["exchange_balance_$slug"] ?: return null

        val outflowStats = statsCalculator.calculate(outflow.dataPoints, outflow.dataPoints.lastOrNull()?.value ?: return null) ?: return null
        val whaleStats = statsCalculator.calculate(whaleTx.dataPoints, whaleTx.dataPoints.lastOrNull()?.value ?: return null) ?: return null

        val outflowHigh = outflowStats.sigmaDeviation > 2.0
        val whaleHigh = whaleStats.sigmaDeviation > 1.5
        val balanceDeclining = statsCalculator.isDeclining(balance.dataPoints, 3)

        if (!outflowHigh || !whaleHigh) return null

        val allConditions = balanceDeclining
        val confidence = resolveConfidence(SignalTypes.WHALE_ACCUMULATION, if (allConditions) 0.85 else 0.70)

        return buildSignal(SignalTypes.WHALE_ACCUMULATION, slug, SignalDirection.LONG, confidence,
            "Whale accumulation detected: outflow ${outflowStats.sigmaDeviation.fmt()}σ, whale tx ${whaleStats.sigmaDeviation.fmt()}σ" +
                if (balanceDeclining) ", balance declining" else "",
            listOf(snapshot("exchange_outflow", outflowStats), snapshot("whale_tx", whaleStats)),
            now)
    }

    private fun checkDistributionExit(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.DISTRIBUTION_EXIT, available, slug)) return null
        if (isDeduplicated(SignalTypes.DISTRIBUTION_EXIT, slug, now)) return null

        val inflow = metrics["exchange_inflow_$slug"] ?: return null
        val ageConsumed = metrics["age_consumed_$slug"] ?: return null
        val mvrv = metrics["mvrv_usd_$slug"] ?: return null

        val inflowStats = statsCalculator.calculate(inflow.dataPoints, inflow.dataPoints.lastOrNull()?.value ?: return null) ?: return null
        val ageStats = statsCalculator.calculate(ageConsumed.dataPoints, ageConsumed.dataPoints.lastOrNull()?.value ?: return null) ?: return null
        val mvrvValue = mvrv.dataPoints.lastOrNull()?.value ?: return null

        if (inflowStats.sigmaDeviation <= 2.0 || ageStats.sigmaDeviation <= 3.0) return null

        val allConditions = mvrvValue > 2.5
        val confidence = resolveConfidence(SignalTypes.DISTRIBUTION_EXIT, if (allConditions) 0.85 else 0.70)

        return buildSignal(SignalTypes.DISTRIBUTION_EXIT, slug, SignalDirection.SHORT, confidence,
            "Distribution exit: inflow ${inflowStats.sigmaDeviation.fmt()}σ, age consumed ${ageStats.sigmaDeviation.fmt()}σ, MVRV=${mvrvValue.fmt()}",
            listOf(snapshot("exchange_inflow", inflowStats), snapshot("age_consumed", ageStats)),
            now)
    }

    private fun checkFomoTop(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.FOMO_TOP, available, slug)) return null
        if (isDeduplicated(SignalTypes.FOMO_TOP, slug, now)) return null

        val social = metrics["social_volume_total_$slug"] ?: return null
        val sentiment = metrics["sentiment_weighted_total_$slug"] ?: return null
        val funding = metrics["total_funding_rates_aggregated_per_asset_$slug"] ?: return null
        val mvrv = metrics["mvrv_usd_$slug"] ?: return null

        val socialStats = statsCalculator.calculate(social.dataPoints, social.dataPoints.lastOrNull()?.value ?: return null) ?: return null
        val sentimentValue = sentiment.dataPoints.lastOrNull()?.value ?: return null
        val fundingValue = funding.dataPoints.lastOrNull()?.value ?: return null
        val fundingStats = statsCalculator.calculate(funding.dataPoints, fundingValue) ?: return null
        val mvrvValue = mvrv.dataPoints.lastOrNull()?.value ?: return null

        // Funding: data-driven anomaly (vs recent funding history) AND positive (overheated longs).
        if (socialStats.sigmaDeviation <= 3.0 || sentimentValue <= 0.8 ||
            fundingValue <= 0.0 || fundingStats.sigmaDeviation <= FUNDING_SIGMA || mvrvValue <= 2.0) return null

        val confidence = resolveConfidence(SignalTypes.FOMO_TOP, 0.70)
        return buildSignal(SignalTypes.FOMO_TOP, slug, SignalDirection.SHORT, confidence,
            "FOMO top: social ${socialStats.sigmaDeviation.fmt()}σ, sentiment=${sentimentValue.fmt()}, funding ${fundingStats.sigmaDeviation.fmt()}σ (${fundingValue.fmt()}), MVRV=${mvrvValue.fmt()}",
            listOf(snapshot("social_volume", socialStats), snapshot("funding", fundingStats)),
            now)
    }

    private fun checkCapitulationBottom(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.CAPITULATION_BOTTOM, available, slug)) return null
        if (isDeduplicated(SignalTypes.CAPITULATION_BOTTOM, slug, now)) return null

        val nrpl = metrics["network_profit_loss_$slug"] ?: return null
        val supplyProfit = metrics["total_supply_in_profit_$slug"] ?: return null
        val sentiment = metrics["sentiment_weighted_total_$slug"] ?: return null
        val outflow = metrics["exchange_outflow_$slug"] ?: return null

        val nrplStats = statsCalculator.calculate(nrpl.dataPoints, nrpl.dataPoints.lastOrNull()?.value ?: return null) ?: return null
        val supplyValue = supplyProfit.dataPoints.lastOrNull()?.value ?: return null
        val sentimentValue = sentiment.dataPoints.lastOrNull()?.value ?: return null
        val outflowStats = statsCalculator.calculate(outflow.dataPoints, outflow.dataPoints.lastOrNull()?.value ?: return null) ?: return null

        if (nrplStats.sigmaDeviation >= -2.0 || supplyValue >= 55.0 || sentimentValue >= -0.5 || outflowStats.sigmaDeviation <= 0.0) return null

        val confidence = resolveConfidence(SignalTypes.CAPITULATION_BOTTOM, 0.70)
        return buildSignal(SignalTypes.CAPITULATION_BOTTOM, slug, SignalDirection.LONG, confidence,
            "Capitulation bottom: losses ${nrplStats.sigmaDeviation.fmt()}σ, supply in profit=${supplyValue.fmt()}%, sentiment=${sentimentValue.fmt()}",
            listOf(snapshot("nrpl", nrplStats), snapshot("exchange_outflow", outflowStats)),
            now)
    }

    private fun checkDerivativeSqueeze(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.DERIVATIVE_SQUEEZE, available, slug)) return null
        if (isDeduplicated(SignalTypes.DERIVATIVE_SQUEEZE, slug, now)) return null

        val funding = metrics["total_funding_rates_aggregated_per_asset_$slug"] ?: return null
        val oi = metrics["total_open_interest_$slug"] ?: return null
        val balance = metrics["exchange_balance_$slug"] ?: return null

        val fundingValue = funding.dataPoints.lastOrNull()?.value ?: return null
        val fundingStats = statsCalculator.calculate(funding.dataPoints, fundingValue) ?: return null
        val oiTrending = statsCalculator.isTrendingUp(oi.dataPoints)
        val balanceDeclining = statsCalculator.isDeclining(balance.dataPoints, 3)

        // Funding: data-driven anomaly (vs recent funding history) AND negative (crowded shorts).
        if (fundingValue >= 0.0 || fundingStats.sigmaDeviation >= -FUNDING_SIGMA || !oiTrending || !balanceDeclining) return null

        val confidence = resolveConfidence(SignalTypes.DERIVATIVE_SQUEEZE, 0.60)
        return buildSignal(SignalTypes.DERIVATIVE_SQUEEZE, slug, SignalDirection.LONG, confidence,
            "Derivative squeeze setup: funding ${fundingStats.sigmaDeviation.fmt()}σ (${fundingValue.fmt()}), OI trending up, balance declining",
            listOf(snapshot("funding", fundingStats)), now)
    }

    private fun checkHealthyTrend(
        slug: String, metrics: Map<String, SantimentMetricData>,
        available: Set<String>, now: Instant,
    ): SantimentSignal? {
        if (!hasRequiredMetrics(SignalTypes.HEALTHY_TREND, available, slug)) return null
        if (isDeduplicated(SignalTypes.HEALTHY_TREND, slug, now)) return null

        val daa = metrics["daily_active_addresses_$slug"] ?: return null
        val dev = metrics["dev_activity_$slug"] ?: return null
        val mvrv = metrics["mvrv_usd_$slug"] ?: return null
        val balance = metrics["exchange_balance_$slug"] ?: return null

        val daaTrending = statsCalculator.isTrendingUp(daa.dataPoints)
        val devStable = statsCalculator.isStableOrIncreasing(dev.dataPoints)
        val mvrvValue = mvrv.dataPoints.lastOrNull()?.value ?: return null
        val balanceDeclining = statsCalculator.isDeclining(balance.dataPoints, 3)

        if (!daaTrending || !devStable || mvrvValue < 1.0 || mvrvValue > 2.5 || !balanceDeclining) return null

        val confidence = resolveConfidence(SignalTypes.HEALTHY_TREND, 0.60)
        return buildSignal(SignalTypes.HEALTHY_TREND, slug, SignalDirection.LONG, confidence,
            "Healthy trend: DAA trending up, dev stable, MVRV=${mvrvValue.fmt()}, balance declining",
            emptyList(), now)
    }

    // --- Helpers ---

    private fun hasRequiredMetrics(ruleId: String, available: Set<String>, slug: String): Boolean {
        val required = MetricRegistry.signalRuleDependencies[ruleId] ?: return false
        return required.all { metric -> available.any { key -> key.startsWith("${metric}_$slug") || key == "${metric}_$slug" } }
    }

    private fun isDeduplicated(signalType: String, slug: String, now: Instant): Boolean {
        val key = "${signalType}_$slug"
        val last = lastSignalTime[key] ?: return false
        return now - last < DEDUP_WINDOW
    }

    private fun resolveConfidence(signalType: String, defaultConfidence: Double): Double {
        val entry = calibrationCache[signalType] ?: return defaultConfidence
        if (entry.sampleCount < config.minOutcomesForSelfTeaching) return entry.baseConfidence
        return entry.adjustedConfidence
    }

    private fun buildSignal(
        type: String, slug: String, direction: SignalDirection, confidence: Double,
        description: String, snapshots: List<MetricSnapshot>, now: Instant,
    ): SantimentSignal {
        val key = "${type}_$slug"
        lastSignalTime[key] = now
        val calibEntry = calibrationCache[type]
        return SantimentSignal(
            id = "sant_${type.lowercase()}_${slug}_${UUID.randomUUID().toString().take(8)}",
            timestamp = now,
            slug = slug,
            signalType = type,
            direction = direction,
            confidence = confidence,
            triggeringMetrics = snapshots,
            description = description,
            calibrationVersion = calibEntry?.lastUpdatedAt?.toEpochMilliseconds()?.toString() ?: "default",
        )
    }

    private fun snapshot(name: String, stats: com.marketdump.santiment.metric.MetricStatistics): MetricSnapshot =
        MetricSnapshot(name, stats.mean + stats.sigmaDeviation * stats.stdDev, stats.mean, stats.stdDev, stats.sigmaDeviation)

    private fun Double.fmt(): String = "%.4f".format(this)
}
