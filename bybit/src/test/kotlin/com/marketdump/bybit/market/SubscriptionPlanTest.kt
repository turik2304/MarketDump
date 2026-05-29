package com.marketdump.bybit.market

import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.model.AssetTier
import com.marketdump.core.model.TrackedAsset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionPlanTest {

    private class FakeTradingUniverse(private val assets: List<TrackedAsset>) : TradingUniverse {
        override fun activeAssets(): List<TrackedAsset> = assets
    }

    private fun btc(tier: AssetTier = AssetTier.TIER_1) =
        TrackedAsset("BTCUSDT", "bitcoin", "BTC", tier)

    private fun eth(tier: AssetTier = AssetTier.TIER_1) =
        TrackedAsset("ETHUSDT", "ethereum", "ETH", tier)

    private fun sol(tier: AssetTier = AssetTier.TIER_2) =
        TrackedAsset("SOLUSDT", "solana", "SOL", tier)

    @Test
    fun `both TIER_1 assets emit four topics each, no extra secondary tickers`() {
        val plan = SubscriptionPlan(FakeTradingUniverse(listOf(btc(), eth())))
        val topics = plan.publicTopics()
        assertEquals(8, topics.size)
        assertTrue(topics.containsAll(listOf(
            "kline.60.BTCUSDT", "kline.240.BTCUSDT", "tickers.BTCUSDT", "allLiquidation.BTCUSDT",
            "kline.60.ETHUSDT", "kline.240.ETHUSDT", "tickers.ETHUSDT", "allLiquidation.ETHUSDT",
        )))
    }

    @Test
    fun `mixed tiers — TIER_1 gets four topics, TIER_2 gets ticker only`() {
        val plan = SubscriptionPlan(FakeTradingUniverse(listOf(btc(), sol())))
        val topics = plan.publicTopics()
        assertEquals(5, topics.size)
        assertTrue(topics.containsAll(listOf(
            "kline.60.BTCUSDT", "kline.240.BTCUSDT", "tickers.BTCUSDT", "allLiquidation.BTCUSDT",
            "tickers.SOLUSDT",
        )))
        // TIER_2 must NOT get kline/liquidation topics
        assertTrue(topics.none { it.startsWith("kline.") && it.endsWith(".SOLUSDT") })
        assertTrue(topics.none { it.startsWith("allLiquidation.SOLUSDT") })
    }

    @Test
    fun `empty universe yields empty topic list`() {
        val plan = SubscriptionPlan(FakeTradingUniverse(emptyList()))
        assertTrue(plan.publicTopics().isEmpty())
        assertTrue(plan.allSymbols.isEmpty())
        assertTrue(plan.primarySymbols.isEmpty())
        assertTrue(plan.secondarySymbols.isEmpty())
    }

    @Test
    fun `primarySymbols and secondarySymbols partition by tier`() {
        val plan = SubscriptionPlan(FakeTradingUniverse(listOf(btc(), sol())))
        assertEquals(listOf("BTCUSDT"), plan.primarySymbols)
        assertEquals(listOf("SOLUSDT"), plan.secondarySymbols)
        assertEquals(listOf("BTCUSDT", "SOLUSDT"), plan.allSymbols)
    }

    @Test
    fun `private topics are stable across universe configurations`() {
        val plan = SubscriptionPlan(FakeTradingUniverse(listOf(btc())))
        assertEquals(listOf("order", "execution", "position", "wallet"), plan.privateTopics)
    }
}
