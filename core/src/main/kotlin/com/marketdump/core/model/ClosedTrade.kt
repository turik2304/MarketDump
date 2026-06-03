package com.marketdump.core.model

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * Exchange-reported closed-position record used by the outcome reconciler (ADR Phase 2a).
 *
 * [updatedTime] is the actual close time from the exchange; it drives the rolling-window
 * bucketing for daily/weekly loss triggers (see [DecisionOutcome.closedAt]).
 *
 * [side] is the exchange-reported side of the closing record. For Bybit `/v5/position/closed-pnl`
 * this is the CLOSING-order side (a short is closed by BUYING → "Buy"/LONG), NOT a reliable position
 * side — outcome matching must NOT gate on it. [orderId] is the closing order's id, used only as a
 * stable de-dupe key (one closed-pnl row ↔ one decision); it does not link back to the open order.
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
    val orderId: String? = null,
)
