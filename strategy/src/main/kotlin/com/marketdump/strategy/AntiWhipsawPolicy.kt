package com.marketdump.strategy

import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The PURE anti-whipsaw cluster/cooldown calculation — extracted verbatim from [AntiWhipsawRestraint]
 * (the Loop 25 STANDING RAIL) so the offline chronological replay can apply the IDENTICAL rule to
 * SIMULATED stop closes without the live class's repository/registry/wall-clock coupling.
 *
 * PUBLIC deliberately: the replay harness lives in `:app` (Gradle module boundary — `internal` would
 * not cross it). Zero IO, zero state, zero clocks: stop-close instants in, decisions out. The live
 * restraint DELEGATES here; its persistence/telemetry/expiry semantics are untouched and remain
 * pinned by `AntiWhipsawRestraintTest`.
 *
 * Boundary semantics are NOT uniform and are preserved exactly from the live code:
 *  - per-symbol cooldown is boundary-INCLUSIVE (`closedAt + cooldown >= now` — mirrors the live
 *    `closedAt >= now - cooldown` repository query bound);
 *  - the global-breaker "still cooling" check is boundary-EXCLUSIVE (`closedAt + cooldown > now`);
 *  - the cluster window is inclusive of BOTH bounds (`tail - lookback <= closedAt <= tail`).
 */
object AntiWhipsawPolicy {

    /** Per-symbol post-STOP_LOSS cooldown: OPENs on the symbol stay blocked through `closedAt + cooldown` (inclusive). */
    fun symbolStillCooling(stopClosedAt: Instant, now: Instant, cooldown: Duration): Boolean =
        stopClosedAt + cooldown >= now

    /** Count of stop closes inside the lookback window ending at [tail], inclusive of both bounds. */
    fun clusterCountEndingAt(stopCloseTimes: List<Instant>, tail: Instant, lookback: Duration): Int {
        val windowStart = tail - lookback
        return stopCloseTimes.count { it >= windowStart && it <= tail }
    }

    /**
     * The NEWEST stop close that is the tail of a still-active qualifying cluster, or null when no
     * cluster is active at [now]. Scanning ALL candidates newest-first (not just the single latest
     * stop) restores an earlier still-cooling cluster when a later ISOLATED stop sits outside its
     * lookback window (reachable when cooldownCycles > lookbackCycles) — the exact live behavior
     * pinned by the restraint's characterization suite. Input order does not matter.
     */
    fun activeClusterTail(
        stopCloseTimes: List<Instant>,
        now: Instant,
        lookback: Duration,
        cooldown: Duration,
        stopCountThreshold: Int,
    ): Instant? = stopCloseTimes.sortedDescending().firstOrNull { candidate ->
        candidate + cooldown > now &&
            clusterCountEndingAt(stopCloseTimes, candidate, lookback) >= stopCountThreshold
    }
}
