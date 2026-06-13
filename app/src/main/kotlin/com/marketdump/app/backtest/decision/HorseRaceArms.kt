package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection
import kotlin.random.Random

/**
 * Null-baseline ARMS for the eval-only horse race (Increment 1; ADR-006 decision-replay family).
 *
 * Each arm picks an entry DIRECTION at the SAME entry timestamp as the actual taken trade; every arm is then
 * simulated through the IDENTICAL exit geometry + cost model ([com.marketdump.app.backtest.ExitRuleBacktestRunner]),
 * so the ONLY thing that varies between arms is direction selection. That isolates the question the ultra
 * analysis raised: does the AI's entry DIRECTION beat a coin flip (B0) or naive trend-following (B1), or is the
 * realized edge just beta? EVAL-ONLY — never authorizes a live change.
 *
 * Scope (honest): this tests direction skill CONDITIONAL on the actual entry timing (the fixture's taken-trade
 * timestamps); it does NOT test entry-timing skill or gate value (B2 / non_actions) — that is a later increment.
 */
internal enum class HorseRaceArm(val armName: String) {
    /** The actual committee direction, RE-SIMULATED from public klines (NOT the Bybit-recorded PnL). */
    A_AI("A-ai"),

    /** Deterministic pseudo-random LONG/SHORT — the luck null (a coin flip). */
    B0_RANDOM("B0-random"),

    /** Naive 4h-slope trend follow — the trivial-TA null. */
    B1_TREND("B1-trend"),
}

internal object HorseRaceArms {

    private const val HASH_PRIME = 1_000_003L

    /**
     * Deterministic, ORDER-INDEPENDENT pseudo-random direction for B0: derived only from the run [seed] and the
     * case identity ([decisionId], [symbol], [entryTimeMs]) — never from list position — so a re-run or a
     * reordered fixture yields the IDENTICAL draw. Distributed via a seeded [Random.nextBoolean]; [String.hashCode]
     * is stable per the JVM spec, so the per-case seed is reproducible across runs.
     */
    fun randomDirection(seed: Long, decisionId: String, symbol: String, entryTimeMs: Long): SignalDirection {
        var h = seed
        h = h * HASH_PRIME + decisionId.hashCode()
        h = h * HASH_PRIME + symbol.hashCode()
        h = h * HASH_PRIME + entryTimeMs
        return if (Random(h).nextBoolean()) SignalDirection.LONG else SignalDirection.SHORT
    }

    /**
     * Naive trend direction for B1 from the lookahead-safe 4h least-squares slope ([FeatureKey.TREND_SLOPE_PCT_4H]):
     * `> 0 ⇒ LONG`, `< 0 ⇒ SHORT`. Returns null when the slope is null (too few klines) or exactly flat — the
     * entry is then UNSCOREABLE for B1 (counted + excluded from B1's summary and the A-vs-B1 delta), never
     * silently coerced to a side.
     */
    fun trendDirection(slopePct4h: Double?): SignalDirection? = when {
        slopePct4h == null -> null
        slopePct4h > 0.0 -> SignalDirection.LONG
        slopePct4h < 0.0 -> SignalDirection.SHORT
        else -> null
    }
}
