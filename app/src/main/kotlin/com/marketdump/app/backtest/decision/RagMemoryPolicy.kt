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
