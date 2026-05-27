package com.marketdump.core.api

import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.model.AssetTier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StaticTradingUniverseTest {

    private val universe: TradingUniverse = StaticTradingUniverse

    @Test
    fun `active assets are exactly BTC and ETH, both TIER_1`() {
        val assets = universe.activeAssets()
        assertEquals(2, assets.size)
        val btc = assets[0]
        assertEquals("BTCUSDT", btc.tradingSymbol)
        assertEquals("bitcoin", btc.santimentSlug)
        assertEquals("BTC", btc.ticker)
        assertEquals(AssetTier.TIER_1, btc.tier)
        val eth = assets[1]
        assertEquals("ETHUSDT", eth.tradingSymbol)
        assertEquals("ethereum", eth.santimentSlug)
        assertEquals("ETH", eth.ticker)
        assertEquals(AssetTier.TIER_1, eth.tier)
    }

    @Test
    fun `tradingSymbols returns BTCUSDT and ETHUSDT in declared order`() {
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), universe.tradingSymbols())
    }

    @Test
    fun `primaryAssets returns both BTC and ETH (no TIER_2)`() {
        assertEquals(2, universe.primaryAssets().size)
        assertTrue(universe.secondaryAssets().isEmpty())
    }

    @Test
    fun `byTradingSymbol is case- and whitespace-tolerant`() {
        assertNotNull(universe.byTradingSymbol("BTCUSDT"))
        assertNotNull(universe.byTradingSymbol("btcusdt"))
        assertNotNull(universe.byTradingSymbol("BtCuSdT"))
        assertNotNull(universe.byTradingSymbol("  BTCUSDT  "))
    }

    @Test
    fun `bySantimentSlug is case- and whitespace-tolerant`() {
        assertNotNull(universe.bySantimentSlug("bitcoin"))
        assertNotNull(universe.bySantimentSlug("BITCOIN"))
        assertNotNull(universe.bySantimentSlug("Bitcoin"))
        assertNotNull(universe.bySantimentSlug("  bitcoin  "))
    }

    @Test
    fun `previously tracked symbols and slugs are absent`() {
        assertNull(universe.byTradingSymbol("SOLUSDT"))
        assertNull(universe.byTradingSymbol("BNBUSDT"))
        assertNull(universe.byTradingSymbol("XRPUSDT"))
        assertNull(universe.bySantimentSlug("solana"))
        assertNull(universe.bySantimentSlug("binancecoin"))
        assertNull(universe.bySantimentSlug("ripple"))
    }

    @Test
    fun `trading symbols and slugs are pairwise unique`() {
        val assets = universe.activeAssets()
        val symbols = assets.map { it.tradingSymbol }
        val slugs = assets.map { it.santimentSlug }
        assertEquals(symbols.size, symbols.toSet().size, "duplicate tradingSymbol values: $symbols")
        assertEquals(slugs.size, slugs.toSet().size, "duplicate santimentSlug values: $slugs")
    }

    @Test
    fun `unknown lookups return null`() {
        assertNull(universe.byTradingSymbol("DOGEUSDT"))
        assertNull(universe.bySantimentSlug("dogecoin"))
        assertNull(universe.byTradingSymbol(""))
        assertNull(universe.bySantimentSlug(""))
    }
}
