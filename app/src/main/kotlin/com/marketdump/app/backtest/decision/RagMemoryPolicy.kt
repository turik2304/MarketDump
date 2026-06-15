package com.marketdump.app.backtest.decision

/**
 * First RAG-shadow consumer (EVAL-ONLY, harness-local). Decides from the candidate's entry-time features +
 * votes + its retrieved [MemoryLookup] (past same-direction outcomes on similar structure). Two modes:
 *
 * - REPORT-ONLY (default, `--filter=ragmemory`): ALWAYS [ReplayAction.TakeRecorded]. It changes nothing — it
 *   exists only so the report can measure retrieval coverage + calibration. This is the honest headline at
 *   N=31, where any veto rule would be statistically meaningless.
 * - CONSERVATIVE VETO (`--filter=ragmemory-veto`): vetoes ONLY on STRONG adverse memory — at least
 *   [minNeighbors] similar past same-direction trades whose aggregate avg-R ≤ [vetoAvgRThreshold] AND
 *   win-rate ≤ [vetoWinRateThreshold]. Fail-open when there is no/insufficient memory (take). Runs through the
 *   SAME subtractive paired gate as the entry filters; at N=31/~7 UTC-days it is expected to be lowBlockN /
 *   statisticalPass=false — that is the honest verdict, not a failure.
 *
 * Uses ONLY the [ExperienceAggregate] — never raw neighbor examples / past model reasoning. Never emits
 * [ReplayAction.DirectionChange] (that would need a paid AI rerun under the augmented prompt — a later loop).
 */
class RagMemoryPolicy(
    val veto: Boolean = false,
    val minNeighbors: Int = 3,
    val vetoAvgRThreshold: Double = -0.5,
    val vetoWinRateThreshold: Double = 0.34,
) : ReplayMemoryPolicy {

    override val name: String = if (veto) {
        "ragmemory-veto(minN=$minNeighbors, avgR<=$vetoAvgRThreshold, winRate<=$vetoWinRateThreshold)"
    } else {
        "ragmemory(report-only)"
    }

    /** Report-only mode never vetoes ⇒ the paired Δnet-R gate is suppressed in the rendered report. */
    override val reportOnly: Boolean get() = !veto

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes, memory: MemoryLookup): ReplayAction {
        if (!veto) return ReplayAction.TakeRecorded
        val agg = memory.aggregate ?: return ReplayAction.TakeRecorded // no memory ⇒ fail-open (take)
        val strongAdverse = agg.neighborCount >= minNeighbors &&
            agg.avgR <= vetoAvgRThreshold &&
            agg.winRate <= vetoWinRateThreshold
        if (!strongAdverse) return ReplayAction.TakeRecorded
        return ReplayAction.Veto(
            "ragmemory: ${agg.neighborCount} similar same-dir trades " +
                "avgR=${"%.3f".format(agg.avgR)} winRate=${"%.2f".format(agg.winRate)}",
        )
    }
}

/**
 * Soft calibration-discount RAG consumer (EVAL-ONLY, harness-local; RAG Increment 2). Where the binary
 * [RagMemoryPolicy] veto drops a trade on backward same-direction history ALONE — so it over-stays into a
 * regime turn (Loop 32: 4 of its 10 dropped LONGs were regime-turn-recovery WINNERS) — this DEFLATES the entry
 * confidence by the neighbor-implied overconfidence gap and RE-APPLIES the live gate, letting a high-conviction
 * signal survive a bad history. It operationalizes the EXACT calibration gap the report-only [RagMemoryPolicy]
 * already measures (agreeing-provider conf − neighbor empirical win-rate; see ReplayMetrics.memoryCoverage).
 *
 * Per case: `gap = conf − neighborWinRate`; `effective = max(0, conf − k·max(0,gap))` (discount ONLY when
 * overconfident, never boost, clamp ≥0). VETO iff the trade PASSED the live gate BEFORE the discount but FAILS
 * it AFTER — a marginal-effect guard, so a proxy/threshold artifact (a taken trade whose proxy already fails the
 * baseline gate) is never blamed on the discount. The discount touches CONFIDENCE only (the consensus term
 * cancels, but is re-evaluated for fidelity). Fail-open (take) on missing confidence/consensus/aggregate.
 * Scored through the SAME paired Δnet-R gate as `ragmemory-veto` (reportOnly=false).
 *
 * [confThreshold] = the PROD min-average-confidence the trades were TAKEN under (0.58, Loop 22), passed in — NOT
 * the harness AppConfig default (0.6). [consensusThreshold] = config.minConsensusRatio (0.667, matches prod).
 * FIDELITY: the live gate's confidence is trust-weighted; this uses the plain-mean AVG_CONFIDENCE proxy
 * (EntryFilter FIDELITY SCOPE) — inert here (trust=1.0 across the whole fixture, DecisionEngineImpl:161-162). A
 * SIGN, never a live-exact replay; promotion/liveEligible stay false.
 */
class RagMemoryDiscountPolicy(
    val k: Double,
    val confThreshold: Double,
    val consensusThreshold: Double,
) : ReplayMemoryPolicy {

    override val name: String =
        "ragmemory-discount(k=$k, conf>=$confThreshold, consensus>=$consensusThreshold) " +
            if (k == PRIMARY_K) "[PRIMARY]" else "[SENSITIVITY; primary k=$PRIMARY_K]"

    /** Discount can veto ⇒ scored through the same paired Δnet-R gate as ragmemory-veto (NOT report-only). */
    override val reportOnly: Boolean get() = false

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes, memory: MemoryLookup): ReplayAction {
        val conf = features[FeatureKey.AVG_CONFIDENCE] ?: return ReplayAction.TakeRecorded
        val consensus = features[FeatureKey.CONSENSUS_SCORE] ?: return ReplayAction.TakeRecorded
        val agg = memory.aggregate ?: return ReplayAction.TakeRecorded // cold-start / no memory ⇒ fail-open
        val gap = conf - agg.winRate
        val effective = (conf - k * maxOf(0.0, gap)).coerceAtLeast(0.0)
        val passesBaseline = consensus >= consensusThreshold && conf >= confThreshold
        val passesDiscounted = consensus >= consensusThreshold && effective >= confThreshold
        if (passesBaseline && !passesDiscounted) {
            return ReplayAction.Veto(
                "ragmemory-discount: k=$k conf=${"%.3f".format(conf)} " +
                    "neighborWinRate=${"%.2f".format(agg.winRate)} gap=${"%.3f".format(gap)} " +
                    "effective=${"%.3f".format(effective)} < conf>=$confThreshold",
            )
        }
        return ReplayAction.TakeRecorded
    }

    companion object {
        /** The ONE pre-registered headline k (predict-before-measure); other registered ks are sensitivity-only. */
        const val PRIMARY_K = 0.5
        /** Pre-registered k register — parseMemory rejects any k outside this (no ad-hoc tuning knob). */
        val K_REGISTER = setOf(0.25, 0.5, 1.0)
    }
}
