package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection

/**
 * PURE consensus-gate reconstruction for the eval-only `--mode=candidate-set` backtest (Loop 36). Resolves each
 * provider's RAW signals into a single vote, then folds the votes into a decision MIRRORING the live
 * [com.marketdump.strategy.DecisionEngineImpl] conviction gate:
 *  - per-provider [resolveProvider] is a verbatim port of [com.marketdump.strategy.ProviderVoteResolver];
 *  - the MIN-PROVIDER guard (≥ [MIN_PROVIDERS] resolved providers) + a strict weighted majority define the
 *    ACTIONABLE population ([majorityDirection]) — what the committee would persist as a considered direction;
 *  - [consensusVote] additionally applies GATE 1 (consensus ratio, NEUTRALs in the denominator) and GATE 2
 *    (mean agreeing-provider confidence).
 *
 * Trust is 1.0 throughout this fixture (frozen genome, sample < min-for-self-teaching ⇒ effectiveTrust = 1.0),
 * so the weighted counts reduce to plain provider counts. No klines, no IO, no AppConfig — fully unit-testable.
 *
 * Scope: a CONVICTION-gate reconstruction, NOT a full live-trade replay. ReversalGuard held-position skips,
 * cooldowns, and risk gates are position-dependent and OUT OF SCOPE (documented in the report).
 */
internal object CandidateGate {

    /** ≥ this many RESOLVED providers (non-null direction, incl. NEUTRAL) for a point to be actionable. */
    const val MIN_PROVIDERS = 2

    /** One provider's resolved vote: [direction] LONG/SHORT/NEUTRAL, or null when it emitted no signals. */
    data class ProviderVote(
        val provider: String,
        val direction: SignalDirection?,
        /** Mean confidence over the signals matching [direction] (the agreeing-confidence the gate averages). */
        val avgMatchingConf: Double?,
    )

    /**
     * Resolve ONE provider's raw signals into a single vote — a verbatim port of
     * [com.marketdump.strategy.ProviderVoteResolver.resolveVote]: LONG/SHORT when strictly more signals favor it,
     * NEUTRAL on a tie (including only-NEUTRAL or zero-vs-zero), null when the provider emitted no signals.
     * [ProviderVote.avgMatchingConf] = mean confidence over the signals matching the resolved direction (the
     * value DecisionEngineImpl averages for the agreeing-confidence gate); null when the direction is null.
     */
    fun resolveProvider(provider: ReplayCandidateProvider): ProviderVote {
        val sigs = provider.signals
        if (sigs.isEmpty()) return ProviderVote(provider.provider, null, null)
        val longCount = sigs.count { directionOf(it.direction) == SignalDirection.LONG }
        val shortCount = sigs.count { directionOf(it.direction) == SignalDirection.SHORT }
        val dir = when {
            longCount > shortCount -> SignalDirection.LONG
            shortCount > longCount -> SignalDirection.SHORT
            else -> SignalDirection.NEUTRAL
        }
        val matching = sigs.filter { directionOf(it.direction) == dir }
        val avgConf = if (matching.isEmpty()) null else matching.map { it.confidence }.average()
        return ProviderVote(provider.provider, dir, avgConf)
    }

    /** Resolve every provider on a candidate point (preserving provider identity for the per-provider strategies). */
    fun resolveAll(point: ReplayCandidatePoint): List<ProviderVote> = point.providers.map { resolveProvider(it) }

    /**
     * The weighted-majority direction over [votes] (trust = 1.0 ⇒ plain counts), gated by the live MIN-PROVIDER
     * guard (≥ [MIN_PROVIDERS] RESOLVED providers) and requiring a STRICT majority (tie ⇒ null). This is BOTH the
     * population-actionability test (non-null ⇒ the committee would persist a considered direction) AND the
     * ALWAYS-TRADE strategy's direction (the considered direction ignoring the conviction thresholds). NEUTRAL
     * votes count toward the resolved total but never win. Returns null when < [MIN_PROVIDERS] resolved providers
     * OR LONG/SHORT counts tie.
     */
    fun majorityDirection(votes: List<ProviderVote>): SignalDirection? {
        val resolved = votes.filter { it.direction != null }
        if (resolved.size < MIN_PROVIDERS) return null
        val nLong = resolved.count { it.direction == SignalDirection.LONG }
        val nShort = resolved.count { it.direction == SignalDirection.SHORT }
        return when {
            nLong > nShort -> SignalDirection.LONG
            nShort > nLong -> SignalDirection.SHORT
            else -> null
        }
    }

    /**
     * The reconstructed CONSENSUS-GATE decision: the [majorityDirection] that ALSO clears GATE 1 (consensus ratio
     * = winning count / total RESOLVED count ≥ [minConsensusRatio]; NEUTRALs are in the denominator) and GATE 2
     * (mean AGREEING-provider confidence ≥ [minAvgConfidence]). Returns the direction to trade, or null = NoAction.
     * Mirrors DecisionEngineImpl with trust = 1.0.
     */
    fun consensusVote(
        votes: List<ProviderVote>,
        minConsensusRatio: Double,
        minAvgConfidence: Double,
    ): SignalDirection? {
        val dir = majorityDirection(votes) ?: return null
        val resolved = votes.filter { it.direction != null }
        val total = resolved.size.toDouble()
        val winning = resolved.count { it.direction == dir }.toDouble()
        val ratio = if (total > 0.0) winning / total else 0.0
        if (ratio < minConsensusRatio) return null
        val agreeingConfs = resolved.filter { it.direction == dir }.mapNotNull { it.avgMatchingConf }
        val avgConf = if (agreeingConfs.isEmpty()) 0.0 else agreeingConfs.average()
        if (avgConf < minAvgConfidence) return null
        return dir
    }

    // Nullable param (the safe general form, matching ReplayFeatures.directionOf) so this never NPEs if a future
    // ReplayCandidateSignal.direction becomes nullable; unknown/null ⇒ null (graceful, like the taken-trade path).
    private fun directionOf(s: String?): SignalDirection? = when (s?.uppercase()) {
        "LONG" -> SignalDirection.LONG
        "SHORT" -> SignalDirection.SHORT
        "NEUTRAL" -> SignalDirection.NEUTRAL
        else -> null
    }
}
