package com.marketdump.core.model

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * Source-neutral journal of one direction evaluation for one (cycle, symbol) — the v2
 * measurement backbone. Written EVERY cycle for BOTH the trading source and the dark
 * trend evaluation (including flat / no-direction reads), so the offline Gate-B sweep
 * gets the exact provider-free decision population instead of reconstructing it from
 * committee-conditioned `analysis_results` timestamps.
 *
 * Timing contract (offline-gate honesty): [evaluatedAt] is when the source resolved;
 * [featureAsOf] is the as-of instant its inputs were windowed to (candle cutoff);
 * [signalPriceObservedAt] is the timestamp of the price tick recorded as [signalPrice].
 */
@Serializable
data class DirectionEvaluationRecord(
    val id: String,
    val cycleId: String?,
    val symbol: String,
    val evaluatedAt: Instant,
    val directionSource: DirectionSourceKind,
    val executionMode: ExecutionMode,
    /** Non-null when the source resolved a tradeable direction. */
    val resolvedDirection: SignalDirection? = null,
    /** Pre-veto direction for gate/floor rejections (the restraint counterfactual side). */
    val consideredDirection: SignalDirection? = null,
    /** Source-native conviction (committee: trust-weighted avg confidence; trend: |slope| pct). */
    val score: Double? = null,
    val signalPrice: Double? = null,
    val signalPriceObservedAt: Instant? = null,
    /** Trend variant when the source is TREND; null for committee. */
    val variant: TrendVariant? = null,
    /** NoDirection/rejection reason; null on a resolved direction. */
    val reason: String? = null,
    /** Named numeric evidence (slope4hPct, slope1dPct, consensusRatio, ...). */
    val evidence: Map<String, Double> = emptyMap(),
    val featureAsOf: Instant? = null,
    /** True for the dark (non-trading) evaluation lane; false for the source that traded. */
    val dark: Boolean,
)
