package com.marketdump.core.model

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The PURE maker-entry quote/chase policy (v2 Increment 2 seam, built now for Gate A). The offline
 * `--mode=maker-fill` replay and the FUTURE live `MakerEntryStateMachine` MUST both consume THIS
 * object — quote arithmetic that exists twice will drift exactly where drift is unmeasurable.
 *
 * Contract (approved v2 spec §3):
 *  - LONG quotes `min(signalPrice, bestBid)` rounded DOWN to the tick; SHORT quotes
 *    `max(signalPrice, bestAsk)` rounded UP — the quote NEVER crosses the book and is NEVER worse
 *    than the original signal price;
 *  - the chase guard is measured FROM THE ORIGINAL SIGNAL PRICE, never from the moving quote
 *    (quote-relative chase is vacuous under the never-worse-than-signal cap);
 *  - all rounding is exact [BigDecimal] against the instrument tick (never floating-point division).
 *
 * Pure and clock-free: prices in, decisions out. Timeout/age windows are the CALLER's loop concern
 * (the replay restricts them to 60s multiples; the live machine enforces them on its own clock).
 */
object MakerEntryPolicy {

    /** [price] rounded DOWN to an exact multiple of [tickSize]. */
    fun tickFloor(price: Double, tickSize: BigDecimal): BigDecimal =
        BigDecimal.valueOf(price).divide(tickSize, 0, RoundingMode.FLOOR).multiply(tickSize)

    /** [price] rounded UP to an exact multiple of [tickSize]. */
    fun tickCeil(price: Double, tickSize: BigDecimal): BigDecimal =
        BigDecimal.valueOf(price).divide(tickSize, 0, RoundingMode.CEILING).multiply(tickSize)

    /**
     * The passive quote for [direction] given the current best bid/ask: joins the book side without
     * crossing, capped at the signal price (never worse). LONG → min(signal, bestBid) floored;
     * SHORT → max(signal, bestAsk) ceiled.
     */
    fun quote(
        direction: SignalDirection,
        signalPrice: Double,
        bestBid: Double,
        bestAsk: Double,
        tickSize: BigDecimal,
    ): BigDecimal {
        require(direction == SignalDirection.LONG || direction == SignalDirection.SHORT) {
            "maker quote needs a tradable direction, got $direction"
        }
        require(tickSize.signum() > 0) { "tickSize must be > 0, got $tickSize" }
        return if (direction == SignalDirection.LONG) {
            tickFloor(minOf(signalPrice, bestBid), tickSize)
        } else {
            tickCeil(maxOf(signalPrice, bestAsk), tickSize)
        }
    }

    /**
     * True when the market has moved ADVERSELY beyond [maxChaseBps] from the ORIGINAL signal —
     * the entry is abandoned rather than chased. Adverse = up for LONG, down for SHORT.
     */
    fun chaseExceeded(
        direction: SignalDirection,
        signalPrice: Double,
        referencePrice: Double,
        maxChaseBps: Double,
    ): Boolean {
        require(signalPrice > 0.0) { "signalPrice must be > 0" }
        val adverseBps = when (direction) {
            SignalDirection.LONG -> (referencePrice - signalPrice) / signalPrice * BPS
            SignalDirection.SHORT -> (signalPrice - referencePrice) / signalPrice * BPS
            else -> return true
        }
        return adverseBps > maxChaseBps
    }

    /** True when the signal is older than [maxSignalAgeSeconds] at [nowMs] — abandon, the thesis is stale. */
    fun signalAgeExceeded(nowMs: Long, signalTimeMs: Long, maxSignalAgeSeconds: Long): Boolean =
        nowMs - signalTimeMs > maxSignalAgeSeconds * 1000L

    /** The chase-loop transition after one unfilled interval. Owned HERE so replay and the future live state machine share it. */
    enum class ChaseAction { KEEP_QUOTE, REQUOTE, ABANDON }

    /**
     * Deterministic timeout/re-quote transition, evaluated after an interval elapsed WITHOUT a fill:
     * the quote survives until it has been up [timeoutIntervals] intervals; on timeout it is replaced
     * (REQUOTE) until [maxRequotes] replacements are spent, then ABANDON. Pure — both the offline
     * adapter and Increment 2's live `MakerEntryStateMachine` MUST route their transitions through
     * this (a second implementation of the chase policy would drift exactly where drift is
     * unmeasurable; Codex review P0).
     */
    fun onUnfilledInterval(
        quoteAgeIntervals: Int,
        timeoutIntervals: Int,
        requotesUsed: Int,
        maxRequotes: Int,
    ): ChaseAction = when {
        quoteAgeIntervals < timeoutIntervals -> ChaseAction.KEEP_QUOTE
        requotesUsed >= maxRequotes -> ChaseAction.ABANDON
        else -> ChaseAction.REQUOTE
    }

    private const val BPS = 10_000.0
}
