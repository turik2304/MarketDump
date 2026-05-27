package com.marketdump.core.config

import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.model.AssetTier
import com.marketdump.core.model.TrackedAsset

/**
 * Hardcoded BTC + ETH universe for the Phase 3 paper run. A future
 * `EngineDrivenTradingUniverse` will read [AppConfig.maxRankByMarketCap] /
 * [AppConfig.minListingAgeDays] / [AppConfig.minVenueDepthUsd] against a
 * market-cap source.
 */
object StaticTradingUniverse : TradingUniverse {
    private val assets: List<TrackedAsset> = listOf(
        TrackedAsset("BTCUSDT", "bitcoin", "BTC", AssetTier.TIER_1),
        TrackedAsset("ETHUSDT", "ethereum", "ETH", AssetTier.TIER_1),
    )

    override fun activeAssets(): List<TrackedAsset> = assets
}
