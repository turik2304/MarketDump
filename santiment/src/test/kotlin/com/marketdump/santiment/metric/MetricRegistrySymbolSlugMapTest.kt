package com.marketdump.santiment.metric

import com.marketdump.core.config.SymbolSlugMap
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Build-time regression guard: every asset polled from Santiment must have a
 * trading-symbol mapping. Without this test, adding an asset to [MetricRegistry.assets]
 * without a matching [SymbolSlugMap] entry silently drops events at runtime.
 */
class MetricRegistrySymbolSlugMapTest {

    @Test
    fun `every tracked asset slug has a SymbolSlugMap entry`() {
        val missing = MetricRegistry.assets
            .map { it.slug }
            .filter { SymbolSlugMap.tradingSymbolForSlug(it) == null }
        assertTrue(missing.isEmpty()) {
            "MetricRegistry.assets contains slug(s) without SymbolSlugMap entries: $missing. " +
                "Add to core/config/SymbolSlugMap.kt or remove from MetricRegistry."
        }
    }

    @Test
    fun `every tracked asset ticker matches the mapped trading symbol prefix`() {
        for (asset in MetricRegistry.assets) {
            val tradingSymbol = SymbolSlugMap.tradingSymbolForSlug(asset.slug)
            assertNotNull(tradingSymbol, "Missing mapping for slug=${asset.slug}")
            assertTrue(tradingSymbol!!.startsWith(asset.ticker)) {
                "Ticker '${asset.ticker}' should be the prefix of mapped symbol '$tradingSymbol' for slug '${asset.slug}'"
            }
        }
    }
}
