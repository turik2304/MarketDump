package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReplayExperienceMemoryTest {

    /** A full 7-feature set; override individual structural features by name. */
    private fun feats(
        ci1h: Double? = 50.0,
        er1h: Double? = 0.5,
        ci4h: Double? = 50.0,
        er4h: Double? = 0.5,
        vol4h: Double? = 1.0,
        slope4h: Double? = 0.1,
        range4h: Double? = 5.0,
    ) = ReplayFeatureSet(
        mapOf(
            FeatureKey.CI_1H to ci1h, FeatureKey.ER_1H to er1h,
            FeatureKey.CI_4H to ci4h, FeatureKey.ER_4H to er4h,
            FeatureKey.VOLATILITY_PCT_4H to vol4h, FeatureKey.TREND_SLOPE_PCT_4H to slope4h,
            FeatureKey.RANGE_PCT_4H to range4h,
        ),
    )

    private fun rec(
        id: String,
        dir: SignalDirection = SignalDirection.LONG,
        entryMs: Long,
        closedMs: Long,
        createdMs: Long = closedMs,
        features: ReplayFeatureSet = feats(),
        r: Double = 1.0,
        pnl: Double = r,
    ) = ExperienceRecord(id, dir, entryMs, closedMs, createdMs, features, r, pnl, "X")

    private fun query(
        id: String = "q",
        dir: SignalDirection = SignalDirection.LONG,
        entryMs: Long,
        features: ReplayFeatureSet = feats(),
        topK: Int = 5,
    ) = ExperienceQuery(id, dir, entryMs, features, topK)

    // ---- scaled-L2 similarity ----

    @Test
    fun `identical structure scores similarity 1`() {
        assertEquals(1.0, ExperienceMemoryIndex.similarity(feats(), feats())!!, 1e-9)
    }

    @Test
    fun `closer structure scores higher similarity, all in 0,1`() {
        val near = ExperienceMemoryIndex.similarity(feats(ci1h = 50.0), feats(ci1h = 55.0))!!
        val far = ExperienceMemoryIndex.similarity(feats(ci1h = 50.0), feats(ci1h = 90.0))!!
        assertTrue(near > far, "closer CI must be more similar ($near vs $far)")
        assertTrue(near in 0.0..1.0 && far in 0.0..1.0)
    }

    @Test
    fun `similarity is deterministic`() {
        val a = feats(ci1h = 51.0, er1h = 0.4)
        val b = feats(ci1h = 58.0, er1h = 0.6)
        assertEquals(ExperienceMemoryIndex.similarity(a, b), ExperienceMemoryIndex.similarity(a, b))
    }

    @Test
    fun `fewer than 5 shared features yields no similarity (never zero-distance)`() {
        val sparse = ReplayFeatureSet(
            mapOf(
                FeatureKey.CI_1H to 50.0, FeatureKey.ER_1H to 0.5,
                FeatureKey.CI_4H to 50.0, FeatureKey.ER_4H to 0.5, // only 4 present
            ),
        )
        assertNull(ExperienceMemoryIndex.similarity(sparse, sparse))
    }

    // ---- dual no-lookahead cutoff (knowledge-time) ----

    @Test
    fun `dual cutoff excludes neighbors whose close OR created time is at-or-after entry`() {
        val entry = 1_000_000L
        val index = ExperienceMemoryIndex(
            listOf(
                rec("before", entryMs = entry - 100_000, closedMs = entry - 10_000, createdMs = entry - 5_000),
                rec("closeEq", entryMs = entry - 100_000, closedMs = entry, createdMs = entry - 5_000), // equality excludes
                rec("createdEq", entryMs = entry - 100_000, closedMs = entry - 10_000, createdMs = entry), // equality excludes
                rec("future", entryMs = entry - 100_000, closedMs = entry + 1, createdMs = entry + 1),
            ),
        )
        val lookup = index.query(query(entryMs = entry))
        assertEquals(1, lookup.eligibleCount)
        assertEquals(listOf("before"), lookup.neighbors.map { it.record.decisionId })
        assertEquals(2, lookup.excludedByFutureClose) // closeEq + future
        assertEquals(1, lookup.excludedByFutureCreated) // createdEq (closed in time, but recorded at entry)
    }

    @Test
    fun `leak guard - a prior-entry trade whose outcome closes after the candidate is invisible`() {
        val entry = 1_000_000L
        // Earlier ENTRY than the candidate, but it closes/was-recorded AFTER the candidate's entry → not a memory.
        val index = ExperienceMemoryIndex(
            listOf(
                rec("prior-entry-late-close", entryMs = entry - 500_000, closedMs = entry + 50_000, createdMs = entry + 60_000),
            ),
        )
        val lookup = index.query(query(entryMs = entry))
        assertTrue(lookup.neighbors.isEmpty())
        assertNull(lookup.aggregate)
        assertEquals(1, lookup.excludedByFutureClose)
    }

    @Test
    fun `self-exclusion and same-direction filtering`() {
        val entry = 1_000_000L
        val index = ExperienceMemoryIndex(
            listOf(
                rec("self", entryMs = entry - 100_000, closedMs = entry - 10_000),
                rec("short", dir = SignalDirection.SHORT, entryMs = entry - 100_000, closedMs = entry - 10_000),
                rec("ok", entryMs = entry - 100_000, closedMs = entry - 10_000),
            ),
        )
        val lookup = index.query(query(id = "self", dir = SignalDirection.LONG, entryMs = entry))
        assertEquals(listOf("ok"), lookup.neighbors.map { it.record.decisionId }) // self + opposite-direction dropped
    }

    // ---- ranking + aggregate ----

    @Test
    fun `topK keeps the most similar neighbors, closest first`() {
        val entry = 1_000_000L
        val index = ExperienceMemoryIndex(
            (1..6).map { i ->
                rec("n$i", entryMs = entry - 100_000, closedMs = entry - 10_000, features = feats(ci1h = 50.0 + i))
            },
        )
        val lookup = index.query(query(entryMs = entry, features = feats(ci1h = 50.0), topK = 3))
        assertEquals(6, lookup.eligibleCount)
        assertEquals(3, lookup.neighbors.size)
        assertEquals(listOf("n1", "n2", "n3"), lookup.neighbors.map { it.record.decisionId }) // closest CI first
    }

    @Test
    fun `aggregate summarizes neighbor outcomes`() {
        val entry = 1_000_000L
        val index = ExperienceMemoryIndex(
            listOf(
                rec("w1", entryMs = entry - 100_000, closedMs = entry - 10_000, r = 2.0, pnl = 2.0),
                rec("l1", entryMs = entry - 100_000, closedMs = entry - 9_000, r = -1.0, pnl = -1.0),
                rec("l2", entryMs = entry - 100_000, closedMs = entry - 8_000, r = -3.0, pnl = -3.0),
            ),
        )
        val agg = index.query(query(entryMs = entry)).aggregate!!
        assertEquals(3, agg.neighborCount)
        assertEquals((2.0 - 1.0 - 3.0) / 3.0, agg.avgR, 1e-9)
        assertEquals(1.0 / 3.0, agg.winRate, 1e-9)
        assertEquals(-3.0, agg.worstR, 1e-9)
    }

    @Test
    fun `no eligible neighbors yields a null aggregate`() {
        val entry = 1_000_000L
        val index = ExperienceMemoryIndex(emptyList())
        val lookup = index.query(query(entryMs = entry))
        assertTrue(lookup.neighbors.isEmpty())
        assertNull(lookup.aggregate)
        assertEquals(0, lookup.eligibleCount)
    }
}
