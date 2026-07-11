package com.marketdump.strategy.direction

import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.ModelPerformanceRepository
import com.marketdump.core.api.ModelPerformanceSnapshot
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingSignal
import com.marketdump.strategy.ProviderVoteResolver
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The v1 3-LLM committee consensus as a [DirectionSource] — a VERBATIM, semantics-preserving
 * lift of the consensus block that lived inline in `DecisionEngineImpl` (dedup → trust →
 * one vote per model → ≥2-provider guard → weighted consensus → consensus-ratio gate →
 * trust-weighted confidence gate). Behavior is pinned by `DecisionEngineConsensusTest`;
 * this class is a lift, not a rewrite — change it only with that suite green.
 *
 * Gate rejections map to [DirectionResolution.NoDirection] preserving each branch's exact
 * legacy reason string and signalConfidence semantics (the reason prefixes are load-bearing:
 * the replay harness classifies `non_actions` rows by them — see `RejectionReasons`).
 */
internal class CommitteeDirectionSource(
    private val config: AppConfig,
    private val modelPerformanceRepo: ModelPerformanceRepository,
) : DirectionSource {

    override val kind: DirectionSourceKind = DirectionSourceKind.COMMITTEE
    override val requiresProviderAnalysis: Boolean = true

    /**
     * Reader-side frozen-policy gate (ADR-001 §11.5.1): below
     * [AppConfig.minOutcomesForSelfTeaching] samples the snapshot is treated as
     * neutral (weight = 1.0), so consensus reduces to the pre-calibration path.
     */
    private fun ModelPerformanceSnapshot?.effectiveTrust(): Double {
        if (this == null) return 1.0
        if (sampleCount < config.minOutcomesForSelfTeaching) return 1.0
        return trustWeight
    }

    override suspend fun resolve(context: DecisionContext): DirectionResolution {
        val symbol = context.symbol

        // Deduplicate analysis results: latest per model (ADR-001 §8.2 counts per model)
        val latestPerModel = context.analysisResults
            .groupBy { it.modelId }
            .mapValues { (_, results) -> results.maxByOrNull { it.timestamp }!! }
            .values.toList()

        // Extract signals only from deduplicated results
        val symbolSignals = latestPerModel.flatMap { it.signals }.filter { it.symbol == symbol }

        if (symbolSignals.isEmpty()) {
            return DirectionResolution.NoDirection(
                source = kind,
                reason = "No signals for $symbol",
                score = 0.0,
            )
        }

        // Load latest trust snapshot per model (ADR-001 §11.5). Empty map → unweighted path.
        val trustByModel = try {
            modelPerformanceRepo.findLatestAll().associateBy { it.modelId }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to load model performance snapshots; falling back to unweighted consensus" }
            emptyMap()
        }

        // Consensus check: one vote per model, weighted by per-model trust (ADR-001 §11.5.2)
        data class ProviderVote(
            val modelId: String,
            val direction: SignalDirection,
            val avgSignalConfidence: Double,
            val trustWeight: Double,
        )

        val providerVotes = latestPerModel.mapNotNull { latest ->
            val direction = ProviderVoteResolver.resolveVote(latest, symbol) ?: return@mapNotNull null
            val providerSignals = latest.signals.filter { it.symbol == symbol }
            val avgConf = providerSignals.filter { it.direction == direction }.map { it.confidence }.average()
            val trust = trustByModel[latest.modelId].effectiveTrust()
            ProviderVote(latest.modelId, direction, avgConf, trust)
        }

        val totalProviders = providerVotes.size

        // Minimum provider guard: need at least 2 providers for consensus (ADR-001 §8.2)
        if (totalProviders < 2) {
            return DirectionResolution.NoDirection(
                source = kind,
                reason = "Insufficient providers ($totalProviders) — need at least 2 for consensus",
                score = symbolSignals.map { it.confidence }.average(),
            )
        }

        // Weighted consensus: neutrals remain in the denominator, so a single strong
        // weighted vote can't pass minConsensusRatio when two models abstained.
        // When all trust = 1.0 this reduces exactly to the legacy unweighted counts.
        val weightedLong = providerVotes.filter { it.direction == SignalDirection.LONG }.sumOf { it.trustWeight }
        val weightedShort = providerVotes.filter { it.direction == SignalDirection.SHORT }.sumOf { it.trustWeight }
        val weightedNeutral = providerVotes.filter { it.direction == SignalDirection.NEUTRAL }.sumOf { it.trustWeight }
        val totalWeight = weightedLong + weightedShort + weightedNeutral

        val consensusDirection: SignalDirection
        val consensusWeight: Double

        if (weightedLong > weightedShort) {
            consensusDirection = SignalDirection.LONG
            consensusWeight = weightedLong
        } else if (weightedShort > weightedLong) {
            consensusDirection = SignalDirection.SHORT
            consensusWeight = weightedShort
        } else {
            val longVotes = providerVotes.count { it.direction == SignalDirection.LONG }
            val shortVotes = providerVotes.count { it.direction == SignalDirection.SHORT }
            return DirectionResolution.NoDirection(
                source = kind,
                reason = "No directional consensus (tied weighted: long=${"%.2f".format(weightedLong)}, short=${"%.2f".format(weightedShort)} from $totalProviders providers [${longVotes}L/${shortVotes}S])",
                score = symbolSignals.map { it.confidence }.average(),
                consideredDirection = SignalDirection.NEUTRAL,
            )
        }

        // Latest price for this symbol, computed BEFORE the rejection gates so a threshold-rejected
        // NoAction can still record the would-be entry. non_actions persistence gates on a non-null
        // hypotheticalEntryPrice (AnalysisCycleWorker), so omitting it here silently drops the record.
        val entryPrice = context.latestEvents
            .filterIsInstance<com.marketdump.core.model.MarketEvent.PriceUpdate>()
            .filter { it.symbol == symbol }
            .maxByOrNull { it.timestamp }?.price ?: 0.0

        val consensusRatio = if (totalWeight > 0.0) consensusWeight / totalWeight else 0.0
        if (consensusRatio < config.minConsensusRatio) {
            return DirectionResolution.NoDirection(
                source = kind,
                reason = "Consensus ${String.format("%.0f", consensusRatio * 100)}% below minimum ${String.format("%.0f", config.minConsensusRatio * 100)}%",
                score = symbolSignals.map { it.confidence }.average(),
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
            )
        }

        // Trust-weighted confidence across agreeing providers. When all trust = 1.0,
        // Σ(w·c) / Σ(w) == mean(c) — identical to the legacy uniform average.
        val agreeing = providerVotes.filter { it.direction == consensusDirection }
        val agreeingWeight = agreeing.sumOf { it.trustWeight }
        val avgConfidence = if (agreeingWeight > 0.0) {
            agreeing.sumOf { it.trustWeight * it.avgSignalConfidence } / agreeingWeight
        } else {
            0.0
        }

        if (avgConfidence < config.minAverageConfidence) {
            return DirectionResolution.NoDirection(
                source = kind,
                reason = "Average confidence ${String.format("%.2f", avgConfidence)} below minimum ${config.minAverageConfidence}",
                score = avgConfidence,
                consideredDirection = consensusDirection,
                hypotheticalEntryPrice = entryPrice.takeIf { it > 0 },
            )
        }

        // The strongest agreeing signal carries the time horizon (legacy `bestSignal`).
        // Reachable only when >=1 provider voted consensusDirection, whose vote implies >=1 raw
        // agreeing signal — actionable error over a bare NPE if that contract ever breaks.
        val bestSignal = symbolSignals
            .filter { it.direction == consensusDirection }
            .maxByOrNull { it.confidence }
            ?: error("consensus direction $consensusDirection has no agreeing raw signals for $symbol — ProviderVoteResolver contract violated")

        return DirectionResolution.Directional(
            source = kind,
            direction = consensusDirection,
            score = avgConfidence,
            consensusRatio = consensusRatio,
            // ADR-005: the committee's reversal bar is its confidence threshold.
            reversalEligible = avgConfidence >= config.reversalConfidenceThreshold,
            rationale = buildRationale(symbolSignals, consensusDirection),
            ruleIds = symbolSignals.mapNotNull { it.signalType },
            timeHorizon = bestSignal.timeHorizon,
            evidence = mapOf(
                "consensusRatio" to consensusRatio,
                "avgConfidence" to avgConfidence,
                "providers" to totalProviders.toDouble(),
            ),
        )
    }

    private fun buildRationale(
        signals: List<TradingSignal>,
        direction: SignalDirection,
    ): String {
        val agreeing = signals.filter { it.direction == direction }
        return agreeing.joinToString("; ") { "${it.signalType ?: "signal"}: ${it.rationale}" }
    }
}
