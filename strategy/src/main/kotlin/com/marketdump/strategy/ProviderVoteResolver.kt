package com.marketdump.strategy

import com.marketdump.core.model.AnalysisResult
import com.marketdump.core.model.SignalDirection

/**
 * Reduces a provider's [AnalysisResult] into a single directional vote for [symbol],
 * mirroring the per-provider dedup logic in [DecisionEngineImpl] (ADR-001 §8.2).
 *
 * Phase 3a shares this helper with the SelfCalibrationWorker so that per-model
 * correctness is measured against the same vote the engine actually used — without
 * this, hit-rate drifts from engine semantics over time.
 */
object ProviderVoteResolver {

    /**
     * @return `LONG`/`SHORT` when strictly more signals favor that direction,
     *         `NEUTRAL` on tie (including zero-vs-zero when only NEUTRAL signals exist),
     *         `null` when the provider emitted no signals for [symbol].
     */
    fun resolveVote(result: AnalysisResult, symbol: String): SignalDirection? {
        val providerSignals = result.signals.filter { it.symbol == symbol }
        if (providerSignals.isEmpty()) return null
        val longCount = providerSignals.count { it.direction == SignalDirection.LONG }
        val shortCount = providerSignals.count { it.direction == SignalDirection.SHORT }
        return when {
            longCount > shortCount -> SignalDirection.LONG
            shortCount > longCount -> SignalDirection.SHORT
            else -> SignalDirection.NEUTRAL
        }
    }
}
