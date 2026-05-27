package com.marketdump.core.model

enum class AssetTier { TIER_1, TIER_2 }

data class TrackedAsset(
    val tradingSymbol: String,
    val santimentSlug: String,
    val ticker: String,
    val tier: AssetTier,
)
