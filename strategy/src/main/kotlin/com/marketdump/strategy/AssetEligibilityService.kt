package com.marketdump.strategy

import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.model.AssetCategory

/**
 * Asset universe eligibility rules (ADR-001 §9.5).
 *
 * Backed by [TradingUniverse] so the eligible set always tracks the active
 * trading universe — no cached allowlist to drift.
 */
internal class AssetEligibilityService(private val tradingUniverse: TradingUniverse) {

    fun isEligible(symbol: String): Boolean =
        tradingUniverse.byTradingSymbol(symbol) != null

    fun categorize(symbol: String): AssetCategory =
        if (isEligible(symbol)) AssetCategory.ELIGIBLE
        else AssetCategory.EXCLUDED_LOW_LIQUIDITY
}
