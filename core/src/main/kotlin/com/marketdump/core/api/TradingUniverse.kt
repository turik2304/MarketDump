package com.marketdump.core.api

import com.marketdump.core.model.AssetTier
import com.marketdump.core.model.TrackedAsset

/**
 * Read-only port returning the active trading-asset universe. Sync on purpose —
 * current consumers are sync, and a future engine-driven implementation can
 * maintain an in-memory snapshot updated in the background.
 *
 * Lookups are case- and whitespace-tolerant so accidental input drift never
 * silently drops a symbol.
 */
interface TradingUniverse {
    fun activeAssets(): List<TrackedAsset>

    fun tradingSymbols(): List<String> = activeAssets().map { it.tradingSymbol }

    fun primaryAssets(): List<TrackedAsset> = activeAssets().filter { it.tier == AssetTier.TIER_1 }

    fun secondaryAssets(): List<TrackedAsset> = activeAssets().filter { it.tier == AssetTier.TIER_2 }

    fun byTradingSymbol(symbol: String): TrackedAsset? =
        activeAssets().firstOrNull { it.tradingSymbol.equals(symbol.trim(), ignoreCase = true) }

    fun bySantimentSlug(slug: String): TrackedAsset? =
        activeAssets().firstOrNull { it.santimentSlug.equals(slug.trim(), ignoreCase = true) }
}
