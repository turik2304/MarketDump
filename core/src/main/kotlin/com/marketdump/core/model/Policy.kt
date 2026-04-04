package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Shared business policy models used across risk, execution, and decision layers.
 */

/**
 * Asset eligibility rules (ADR-001 §9.5).
 */
@Serializable
data class AssetUniversePolicy(
    val maxRankByMarketCap: Int = 30,
    val minListingAgeDays: Int = 90,
    val minVenueDepthUsd: Double = 500_000.0,
    val depthWithinPercent: Double = 2.0,
    val excludedCategories: List<String> = listOf("memecoin", "leveraged_token", "rebasing_token"),
    val primaryInstrument: String = "USDT_PERP",
)

/**
 * Current fallback state representing an active operating constraint (ADR-001 §10.2).
 */
@Serializable
data class FallbackState(
    val mode: FallbackMode,
    val trigger: FallbackTrigger? = null,
    val activatedAt: Instant? = null,
    val expiresAt: Instant? = null,
    val description: String = "",
)
