package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for the soft calibration-discount RAG policy (RAG Increment 2). Pure: builds feature sets + a
 * stub [MemoryLookup] directly (no klines, no runner). The discount's decide() reads ONLY conf (AVG_CONFIDENCE),
 * consensus (CONSENSUS_SCORE) and the neighbor empirical win-rate (aggregate.winRate).
 */
class RagMemoryDiscountPolicyTest {

    private val noVotes = ProviderVotes(emptyList())

    /** conf = AVG_CONFIDENCE, consensus = CONSENSUS_SCORE; either may be null to exercise fail-open. */
    private fun features(conf: Double?, consensus: Double?) = ReplayFeatureSet(
        mapOf(FeatureKey.AVG_CONFIDENCE to conf, FeatureKey.CONSENSUS_SCORE to consensus),
    )

    /** A memory lookup with the given neighbor empirical win-rate; null ⇒ no aggregate (cold-start). */
    private fun memory(winRate: Double?, neighborCount: Int = 5, avgR: Double = -1.0): MemoryLookup {
        val agg = winRate?.let {
            ExperienceAggregate(neighborCount = neighborCount, avgR = avgR, winRate = it, worstR = avgR, avgSimilarity = 0.9)
        }
        val q = ExperienceQuery("cand", SignalDirection.LONG, 1_000L, ReplayFeatureSet(emptyMap()))
        return MemoryLookup(
            query = q, neighbors = emptyList(), aggregate = agg, eligibleCount = neighborCount,
            excludedByFutureClose = 0, excludedByFutureCreated = 0, excludedTooFewFeatures = 0,
        )
    }

    private fun discount(k: Double) = RagMemoryDiscountPolicy(k = k, confThreshold = 0.58, consensusThreshold = 0.667)

    @Test
    fun `discount KEEPS a very-high-conviction case the binary veto DROPS`() {
        val f = features(conf = 0.98, consensus = 0.70)
        val mem = memory(winRate = 0.30) // adverse: avgR -1.0, winRate 0.30, count 5
        // binary veto drops it (count>=3, avgR<=-0.5, winRate<=0.34) — backward history alone.
        assertTrue(RagMemoryPolicy(veto = true).decide(f, noVotes, mem) is ReplayAction.Veto)
        // discount keeps it: gap=0.68, eff=0.98-0.5*0.68=0.64 >= 0.58 — conviction overcomes history.
        assertTrue(discount(0.5).decide(f, noVotes, mem) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `discount DROPS a low-conviction adverse-memory case`() {
        // conf 0.60 (just over the gate), winRate 0.0 ⇒ gap 0.60, eff 0.30 < 0.58
        assertTrue(discount(0.5).decide(features(0.60, 0.70), noVotes, memory(0.0)) is ReplayAction.Veto)
    }

    @Test
    fun `not overconfident (gap less-equal 0) is a no-op even at modest confidence`() {
        // winRate 0.80 >= conf 0.60 ⇒ gap negative ⇒ no discount (never boost) ⇒ take
        assertTrue(discount(1.0).decide(features(0.60, 0.70), noVotes, memory(0.80)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `cold-start (no aggregate) fails open`() {
        assertTrue(discount(0.5).decide(features(0.60, 0.70), noVotes, memory(null)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `null confidence fails open`() {
        assertTrue(discount(0.5).decide(features(null, 0.70), noVotes, memory(0.0)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `null consensus fails open`() {
        assertTrue(discount(0.5).decide(features(0.90, null), noVotes, memory(0.0)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `effective at the threshold is kept, just below is dropped`() {
        // conf+winRate=1.16 ⇒ eff exactly 0.58 at k=0.5 ⇒ kept (>=)
        assertTrue(discount(0.5).decide(features(0.86, 0.70), noVotes, memory(0.30)) is ReplayAction.TakeRecorded)
        // winRate 0.28 ⇒ gap 0.58 ⇒ eff 0.57 < 0.58 ⇒ dropped
        assertTrue(discount(0.5).decide(features(0.86, 0.70), noVotes, memory(0.28)) is ReplayAction.Veto)
    }

    @Test
    fun `marginal-effect guard - baseline already failing conf is never attributed to the discount`() {
        // conf 0.55 < 0.58 ⇒ passesBaseline false ⇒ take (a proxy artifact, not a discount drop)
        assertTrue(discount(1.0).decide(features(0.55, 0.70), noVotes, memory(0.0)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `marginal-effect guard - baseline already failing consensus is never attributed to the discount`() {
        // consensus 0.50 < 0.667 ⇒ passesBaseline false ⇒ take
        assertTrue(discount(1.0).decide(features(0.90, 0.50), noVotes, memory(0.0)) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `bigger k drops more (monotonic)`() {
        val f = features(0.80, 0.70)
        val mem = memory(0.20) // gap 0.60
        assertTrue(discount(0.25).decide(f, noVotes, mem) is ReplayAction.TakeRecorded) // eff 0.65 >= 0.58
        assertTrue(discount(0.5).decide(f, noVotes, mem) is ReplayAction.Veto)            // eff 0.50 < 0.58
        assertTrue(discount(1.0).decide(f, noVotes, mem) is ReplayAction.Veto)            // eff 0.20 < 0.58
    }

    @Test
    fun `max discount clamps effective to its floor and drops`() {
        // k=1.0, conf 0.58, winRate 0.0 ⇒ gap 0.58, eff 0.0 (floor) < 0.58 ⇒ drop
        assertTrue(discount(1.0).decide(features(0.58, 0.70), noVotes, memory(0.0)) is ReplayAction.Veto)
    }

    @Test
    fun `name embeds k, thresholds, and the primary-vs-sensitivity role`() {
        assertTrue(discount(0.5).name.contains("k=0.5") && discount(0.5).name.contains("[PRIMARY]"))
        assertTrue(discount(0.25).name.contains("[SENSITIVITY"))
        assertEquals(false, discount(0.5).reportOnly) // scored through the paired gate, not report-only
    }
}
