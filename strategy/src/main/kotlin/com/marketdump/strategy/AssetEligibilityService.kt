package com.marketdump.strategy

import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AssetCategory

/**
 * Asset universe eligibility rules (ADR-001 §9.5).
 *
 * Currently uses a static allowlist of eligible symbols.
 * TODO: Replace with dynamic ranking from market data when available.
 */
internal class AssetEligibilityService(private val config: AppConfig) {

    private val eligibleSymbols = setOf(
        "BTCUSDT", "ETHUSDT",
        "SOLUSDT", "BNBUSDT", "XRPUSDT", "ADAUSDT", "AVAXUSDT", "LINKUSDT",
    )

    private val excludedCategories = setOf(
        AssetCategory.EXCLUDED_MEMECOIN,
        AssetCategory.EXCLUDED_LEVERAGED,
        AssetCategory.EXCLUDED_REBASING,
        AssetCategory.EXCLUDED_LOW_LIQUIDITY,
        AssetCategory.EXCLUDED_NEW_LISTING,
    )

    fun isEligible(symbol: String): Boolean = symbol.uppercase() in eligibleSymbols

    fun categorize(symbol: String): AssetCategory =
        if (isEligible(symbol)) AssetCategory.ELIGIBLE
        else AssetCategory.EXCLUDED_LOW_LIQUIDITY
}
