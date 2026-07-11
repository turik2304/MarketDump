package com.marketdump.core.api

import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import kotlinx.serialization.Serializable

/**
 * Resolves the trade DIRECTION for one (cycle, symbol) — the v2 seam that lets the
 * committee-consensus path and the mechanical trend rule swap behind config
 * ([com.marketdump.core.config.AppConfig.directionSource]) without touching the
 * decision tail (ReversalGuard, fallback gates, ATR exits, risk, sizing, persistence).
 *
 * Contract: resolve() owns everything that turns raw inputs into a direction —
 * including the source's OWN conviction gates. A gate rejection is a [DirectionResolution.NoDirection]
 * (which the engine maps to NoAction → non_actions), never an exception.
 */
interface DirectionSource {
    val kind: DirectionSourceKind

    /**
     * True when this source consumes AI provider analysis: the cycle worker fans out
     * providers (and pays for them) ONLY for such sources. Trend-style sources return
     * false and the whole provider path (spend cap, analysis_results, AI fallbacks)
     * is skipped for the trade path.
     */
    val requiresProviderAnalysis: Boolean

    suspend fun resolve(context: DecisionContext): DirectionResolution
}

/**
 * Source-neutral direction resolution. No fake cross-source "confidence": [Directional.score]
 * is source-NATIVE (committee = trust-weighted avg confidence of agreeing providers;
 * trend = |4h slope| in %/candle) and is interpreted only alongside [source].
 */
@Serializable
sealed interface DirectionResolution {
    val source: DirectionSourceKind

    /** Named numeric evidence for stamping/telemetry (e.g. slope4hPct, slope1dPct, consensusRatio). */
    val evidence: Map<String, Double>

    @Serializable
    data class Directional(
        override val source: DirectionSourceKind,
        /** LONG or SHORT — a NEUTRAL/flat read must be a [NoDirection], never a Directional. */
        val direction: SignalDirection,
        /** Source-native conviction score (see interface doc). */
        val score: Double,
        /**
         * Committee: weighted consensus ratio (the legacy `consensusScore` decision stamp).
         * NULL for single-rule sources — a fabricated "100% consensus" would corrupt every
         * consumer that reads consensusScore as a real committee measurement.
         */
        val consensusRatio: Double?,
        /**
         * Whether this resolution ALSO clears the source's reversal bar (ADR-005):
         * committee = avgConfidence >= reversalConfidenceThreshold; trend = the slope
         * floor passed (the floor IS the trend source's bar — no synthetic 0-1 mapping
         * is ever compared against the committee's 0.75).
         */
        val reversalEligible: Boolean,
        val rationale: String,
        val ruleIds: List<String> = emptyList(),
        val timeHorizon: TimeHorizon,
        /**
         * The as-of instant (epoch ms) the source's inputs were windowed to — the journal's
         * feature-timing anchor. Sources that own their candle fetch (trend) stamp it; the
         * committee leaves it null (provider windows are the providers' own).
         */
        val featureAsOfMs: Long? = null,
        override val evidence: Map<String, Double> = emptyMap(),
    ) : DirectionResolution

    @Serializable
    data class NoDirection(
        override val source: DirectionSourceKind,
        val reason: String,
        val consideredDirection: SignalDirection? = null,
        /**
         * Source-native score for restraint persistence; null when no meaningful value
         * exists (e.g. no signals at all / insufficient kline history). Committee branches
         * preserve their legacy per-branch signalConfidence semantics here exactly.
         */
        val score: Double? = null,
        /** Would-be entry for non_actions counterfactual scoring; null drops persistence (legacy behavior). */
        val hypotheticalEntryPrice: Double? = null,
        /**
         * Source-native strength of the considered direction (trend: |4h slope| %/candle) —
         * populated by the SOURCE at construction so consumers never reach into [evidence]
         * with source-specific keys. Null for committee (its native measure is [score]).
         */
        val directionStrength: Double? = null,
        /** See [Directional.featureAsOfMs]. */
        val featureAsOfMs: Long? = null,
        override val evidence: Map<String, Double> = emptyMap(),
    ) : DirectionResolution
}
