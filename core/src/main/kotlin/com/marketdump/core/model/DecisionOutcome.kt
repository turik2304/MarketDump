package com.marketdump.core.model

import kotlin.time.Duration
import kotlinx.serialization.Serializable

/**
 * Real or simulated outcome of a trading decision.
 */
@Serializable
data class DecisionOutcome(
    val decisionId: String,
    val entryPrice: Double,
    val exitPrice: Double,
    val pnlAbsolute: Double,
    val pnlPercent: Double,
    val duration: Duration,
    val maxDrawdown: Double,
    val maxProfit: Double,
    val exitReason: ExitReason,
    val marketConditions: String,
    val modelPerformance: Map<String, Boolean>,
)
