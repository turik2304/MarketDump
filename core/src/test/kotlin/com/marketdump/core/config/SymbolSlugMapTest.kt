package com.marketdump.core.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SymbolSlugMapTest {

    @Test
    fun `tradingSymbolForSlug resolves all eight tracked assets`() {
        assertEquals("BTCUSDT", SymbolSlugMap.tradingSymbolForSlug("bitcoin"))
        assertEquals("ETHUSDT", SymbolSlugMap.tradingSymbolForSlug("ethereum"))
        assertEquals("SOLUSDT", SymbolSlugMap.tradingSymbolForSlug("solana"))
        assertEquals("BNBUSDT", SymbolSlugMap.tradingSymbolForSlug("binancecoin"))
        assertEquals("XRPUSDT", SymbolSlugMap.tradingSymbolForSlug("ripple"))
        assertEquals("ADAUSDT", SymbolSlugMap.tradingSymbolForSlug("cardano"))
        assertEquals("AVAXUSDT", SymbolSlugMap.tradingSymbolForSlug("avalanche"))
        assertEquals("LINKUSDT", SymbolSlugMap.tradingSymbolForSlug("chainlink"))
    }

    @Test
    fun `slugForTradingSymbol resolves all eight tracked assets`() {
        assertEquals("bitcoin", SymbolSlugMap.slugForTradingSymbol("BTCUSDT"))
        assertEquals("ethereum", SymbolSlugMap.slugForTradingSymbol("ETHUSDT"))
        assertEquals("solana", SymbolSlugMap.slugForTradingSymbol("SOLUSDT"))
        assertEquals("binancecoin", SymbolSlugMap.slugForTradingSymbol("BNBUSDT"))
        assertEquals("ripple", SymbolSlugMap.slugForTradingSymbol("XRPUSDT"))
        assertEquals("cardano", SymbolSlugMap.slugForTradingSymbol("ADAUSDT"))
        assertEquals("avalanche", SymbolSlugMap.slugForTradingSymbol("AVAXUSDT"))
        assertEquals("chainlink", SymbolSlugMap.slugForTradingSymbol("LINKUSDT"))
    }

    @Test
    fun `lookups are case insensitive and whitespace tolerant`() {
        assertEquals("BTCUSDT", SymbolSlugMap.tradingSymbolForSlug("BITCOIN"))
        assertEquals("BTCUSDT", SymbolSlugMap.tradingSymbolForSlug("Bitcoin"))
        assertEquals("BTCUSDT", SymbolSlugMap.tradingSymbolForSlug("  bitcoin  "))
        assertEquals("ethereum", SymbolSlugMap.slugForTradingSymbol("ethusdt"))
        assertEquals("ethereum", SymbolSlugMap.slugForTradingSymbol(" ETHUSDT "))
    }

    @Test
    fun `unknown slug returns null`() {
        assertNull(SymbolSlugMap.tradingSymbolForSlug("dogecoin"))
        assertNull(SymbolSlugMap.tradingSymbolForSlug(""))
    }

    @Test
    fun `unknown trading symbol returns null`() {
        assertNull(SymbolSlugMap.slugForTradingSymbol("DOGEUSDT"))
        assertNull(SymbolSlugMap.slugForTradingSymbol(""))
    }

    @Test
    fun `known slugs and symbols expose stable sets`() {
        assertEquals(8, SymbolSlugMap.knownSlugs().size)
        assertEquals(8, SymbolSlugMap.knownTradingSymbols().size)
    }
}
