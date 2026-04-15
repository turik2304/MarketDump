package com.marketdump.core.model

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * Exchange-reported closed-position record used by the outcome reconciler (ADR Phase 2a).
 *
 * [updatedTime] is the actual close time from the exchange; it drives the rolling-window
 * bucketing for daily/weekly loss triggers (see [DecisionOutcome.closedAt]).
 *
 * Fees are netted into [closedPnlUsd] by Bybit — no separate fee field.
 */
@Serializable
data class ClosedTrade(
    val symbol: String,
    val side: SignalDirection,
    val avgEntryPrice: Double,
    val avgExitPrice: Double,
    val closedSize: Double,
    val closedPnlUsd: Double,
    val createdTime: Instant,
    val updatedTime: Instant,
    val execType: String,
    val orderLinkId: String?,
)
