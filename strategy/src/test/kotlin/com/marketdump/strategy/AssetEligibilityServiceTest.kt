package com.marketdump.strategy

import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.model.AssetCategory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AssetEligibilityServiceTest {

    private val service = AssetEligibilityService(StaticTradingUniverse)

    @Test
    fun `BTCUSDT and ETHUSDT are eligible`() {
        assertTrue(service.isEligible("BTCUSDT"))
        assertTrue(service.isEligible("ETHUSDT"))
    }

    @Test
    fun `previously tracked symbols are now excluded`() {
        assertFalse(service.isEligible("SOLUSDT"))
        assertFalse(service.isEligible("BNBUSDT"))
        assertFalse(service.isEligible("XRPUSDT"))
        assertFalse(service.isEligible("ADAUSDT"))
        assertFalse(service.isEligible("AVAXUSDT"))
        assertFalse(service.isEligible("LINKUSDT"))
    }

    @Test
    fun `isEligible is case-insensitive`() {
        assertTrue(service.isEligible("btcusdt"))
        assertTrue(service.isEligible("BtCuSdT"))
    }

    @Test
    fun `categorize maps eligibility to AssetCategory`() {
        assertEquals(AssetCategory.ELIGIBLE, service.categorize("BTCUSDT"))
        assertEquals(AssetCategory.EXCLUDED_LOW_LIQUIDITY, service.categorize("SOLUSDT"))
    }

    @Test
    fun `unknown symbols are excluded`() {
        assertFalse(service.isEligible("DOGEUSDT"))
        assertFalse(service.isEligible(""))
    }
}
