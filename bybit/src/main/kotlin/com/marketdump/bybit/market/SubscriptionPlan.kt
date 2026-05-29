package com.marketdump.bybit.market

import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.model.AssetTier

/**
 * Defines which symbols and WebSocket topics the Bybit collector subscribes to.
 *
 * Symbol universe comes from [TradingUniverse] (single source of truth).
 * TIER_1 (primary) assets get full coverage: klines, tickers, liquidations.
 * TIER_2 (secondary) assets get tickers only.
 * Private topics: order, execution, position, wallet.
 */
internal class SubscriptionPlan(private val tradingUniverse: TradingUniverse) {

    val primarySymbols: List<String>
        get() = tradingUniverse.primaryAssets().map { it.tradingSymbol }

    val secondarySymbols: List<String>
        get() = tradingUniverse.secondaryAssets().map { it.tradingSymbol }

    val allSymbols: List<String>
        get() = tradingUniverse.tradingSymbols()

    fun publicTopics(): List<String> = buildList {
        // Snapshot once per call so a future snapshot-backed universe can't
        // change between primary/secondary partitioning and topic emission.
        val (primary, secondary) = tradingUniverse.activeAssets()
            .partition { it.tier == AssetTier.TIER_1 }
        for (asset in primary) {
            add("kline.60.${asset.tradingSymbol}")
            add("kline.240.${asset.tradingSymbol}")
            add("tickers.${asset.tradingSymbol}")
            // Bybit v5 deprecated `liquidation.{symbol}` in favour of `allLiquidation.{symbol}`.
            add("allLiquidation.${asset.tradingSymbol}")
        }
        for (asset in secondary) {
            add("tickers.${asset.tradingSymbol}")
        }
    }

    val privateTopics = listOf("order", "execution", "position", "wallet")
}
