package com.marketdump.app.backtest.decision

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EntryFilterTest {

    private fun features(vararg pairs: Pair<FeatureKey, Double?>) = ReplayFeatureSet(mapOf(*pairs))
    private val noVotes = ProviderVotes(emptyList())

    @Test
    fun `registry resolves built-in filters`() {
        assertTrue(FilterRegistry.parse("erchop") is ErChoppinessFilter)
        assertTrue(FilterRegistry.parse("minconf") is MinAvgConfidenceFilter)
        assertEquals(0.6, (FilterRegistry.parse("minconf:0.6") as MinAvgConfidenceFilter).threshold)
        assertTrue(FilterRegistry.parse("ci_1h:gt:61.8") is ThresholdFilter)
    }

    @Test
    fun `unknown feature key is rejected (oracle-safety allowlist)`() {
        // A malformed spec must NOT be able to key off the realized outcome.
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("pnl_percent:gt:0") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("exit_reason:gt:0") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("ci_1h:bogusop:1") }
    }

    @Test
    fun `threshold filter vetoes when predicate holds and fails open on a null feature`() {
        val f = FilterRegistry.parse("ci_1h:gt:61.8")
        assertTrue(f.decide(features(FeatureKey.CI_1H to 70.0), noVotes) is ReplayAction.Veto)
        assertTrue(f.decide(features(FeatureKey.CI_1H to 50.0), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(features(FeatureKey.CI_1H to null), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `erchop vetoes choppy or inefficient entries, keeps trendy, fails open on nulls`() {
        val f = ErChoppinessFilter()
        assertTrue(f.decide(features(FeatureKey.CI_1H to 70.0, FeatureKey.ER_1H to 0.8), noVotes) is ReplayAction.Veto)
        assertTrue(f.decide(features(FeatureKey.CI_1H to 40.0, FeatureKey.ER_1H to 0.2), noVotes) is ReplayAction.Veto)
        assertTrue(f.decide(features(FeatureKey.CI_1H to 40.0, FeatureKey.ER_1H to 0.6), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(features(FeatureKey.CI_1H to null, FeatureKey.ER_1H to null), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `minconf vetoes low agreeing-confidence and fails open on null`() {
        val f = MinAvgConfidenceFilter(0.58)
        assertTrue(f.decide(features(FeatureKey.AVG_CONFIDENCE to 0.50), noVotes) is ReplayAction.Veto)
        assertTrue(f.decide(features(FeatureKey.AVG_CONFIDENCE to 0.70), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(features(FeatureKey.AVG_CONFIDENCE to null), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `registry resolves ragmemory-discount with default and explicit k plus threaded thresholds`() {
        assertTrue(FilterRegistry.isMemory("ragmemory-discount"))
        assertTrue(FilterRegistry.isMemory("ragmemory-discount:0.25"))
        val d = FilterRegistry.parseMemory("ragmemory-discount") as RagMemoryDiscountPolicy
        assertEquals(RagMemoryDiscountPolicy.PRIMARY_K, d.k)
        assertEquals(0.58, d.confThreshold) // PROD gate default, not the harness 0.6
        assertEquals(0.667, d.consensusThreshold)
        assertEquals(0.25, (FilterRegistry.parseMemory("ragmemory-discount:0.25") as RagMemoryDiscountPolicy).k)
        assertEquals(1.0, (FilterRegistry.parseMemory("ragmemory-discount:1.0") as RagMemoryDiscountPolicy).k)
        val custom = FilterRegistry.parseMemory(
            "ragmemory-discount:0.5", confThreshold = 0.60, consensusThreshold = 0.70,
        ) as RagMemoryDiscountPolicy
        assertEquals(0.60, custom.confThreshold)
        assertEquals(0.70, custom.consensusThreshold)
    }

    @Test
    fun `ragmemory-discount rejects an out-of-register or non-numeric k`() {
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parseMemory("ragmemory-discount:0.7") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parseMemory("ragmemory-discount:0.75") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parseMemory("ragmemory-discount:abc") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parseMemory("ragmemory-discount:") }
        // a memory spec must route through parseMemory(), never parse()
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("ragmemory-discount:0.5") }
    }

    @Test
    fun `registry resolves trend-align with default and explicit registered margins`() {
        assertEquals(TrendAlignFilter.PRIMARY_MARGIN, (FilterRegistry.parse("trend-align") as TrendAlignFilter).margin)
        assertEquals(0.05, (FilterRegistry.parse("trend-align:0.05") as TrendAlignFilter).margin)
        assertEquals(0.1, (FilterRegistry.parse("trend-align:0.1") as TrendAlignFilter).margin)
    }

    @Test
    fun `trend-align rejects empty, non-numeric, non-finite, negative, and out-of-register margins`() {
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:abc") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:NaN") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:Infinity") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:-0.01") }
        assertThrows(IllegalArgumentException::class.java) { FilterRegistry.parse("trend-align:0.02") }
    }
}
