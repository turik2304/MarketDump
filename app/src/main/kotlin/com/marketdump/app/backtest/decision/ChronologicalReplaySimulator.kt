package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.model.SignalDirection
import com.marketdump.strategy.AntiWhipsawPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The DEPLOYABLE chronological simulation (Gate B pass 2 / Gate A primary) — the harness's FIRST
 * cross-entry state machine. Every existing replay mode scores points independently; this one replays
 * an arm SEQUENTIALLY with the live gate chain, so "would this arm have been tradeable AS DEPLOYED"
 * is answered with position occupancy, cooldowns, anti-whipsaw and loss-halts included.
 *
 * Fidelity contract (mirrors the deployed worker/risk chain; every exclusion is REPORTED, never silent):
 *  - starts from an explicitly-reported CLEAN/FLAT state (no prior-portfolio reconstruction);
 *  - one position per symbol; entries only when flat (occupancy);
 *  - an OPPOSITE directional signal while holding is SUPPRESSED, never flipped — the live default is
 *    `reversalShadowMode=true` (shadow closes only); the caller must refuse a primary run otherwise;
 *  - open-anchored [ChronoProfile.cooldownMinutes] (the v1 open cooldown);
 *  - anti-whipsaw per-symbol post-stop cooldown + global loss-cluster breaker via the SAME pure
 *    [AntiWhipsawPolicy] the live rail delegates to, fed by SIMULATED stop closes;
 *  - rolling daily/weekly loss halts in R-SPACE: 1R ≡ [ChronoProfile.maxRiskPerTradePercent] of the
 *    portfolio, so dailyCapR = maxDailyLossPercent / maxRiskPerTradePercent (documented normalization);
 *  - exits settle when KNOWABLE (the resolving path candle's CLOSE — [ExitRuleBacktestRunner.TimedTouch]);
 *    open trades stay occupied until their simulated exit or the common cutoff (never released by the
 *    48h scoring horizon);
 *  - fixed 1R sizing; exchange margin/leverage NOT simulated (analytically non-binding for the current
 *    2-symbol universe at 5%-per-position / 30% total caps — reported, not modeled).
 */
internal class ChronologicalReplaySimulator(private val profile: ChronoProfile) {

    /**
     * The decision-affecting deployment profile. Primary runs MUST construct this from an explicit
     * operator-supplied profile file (repo defaults differ from prod — implicit defaults are refused
     * upstream in the mode runner); the report echoes + hashes every field.
     */
    data class ChronoProfile(
        val cycleMinutes: Int,
        val cooldownMinutes: Int,
        val antiWhipsawEnabled: Boolean,
        val antiWhipsawStopCountThreshold: Int,
        val antiWhipsawLookbackCycles: Int,
        val antiWhipsawCooldownCycles: Int,
        val maxDailyLossPercent: Double,
        val maxWeeklyLossPercent: Double,
        val maxRiskPerTradePercent: Double,
        val reversalShadowMode: Boolean,
    ) {
        val whipsawLookback: Duration get() = (cycleMinutes * antiWhipsawLookbackCycles).minutes
        val whipsawCooldown: Duration get() = (cycleMinutes * antiWhipsawCooldownCycles).minutes
        val dailyCapR: Double get() = maxDailyLossPercent / maxRiskPerTradePercent
        val weeklyCapR: Double get() = maxWeeklyLossPercent / maxRiskPerTradePercent
    }

    /** Per-gate suppression reasons (stable report keys; every suppression scores the point 0R). */
    object Suppression {
        const val OCCUPIED = "occupied"
        const val REVERSAL_SUPPRESSED = "reversal_suppressed_shadow_mode"
        const val OPEN_COOLDOWN = "open_cooldown"
        const val WHIPSAW_SYMBOL_COOLDOWN = "whipsaw_symbol_cooldown"
        const val WHIPSAW_GLOBAL_BREAKER = "whipsaw_global_breaker"
        const val DAILY_LOSS_HALT = "daily_loss_halt"
        const val WEEKLY_LOSS_HALT = "weekly_loss_halt"
        const val NO_ATR = "no_atr_for_direction"
        const val ENTRY_ABANDONED = "entry_abandoned"
    }

    data class ChronoTrade(
        val pointKey: String,
        val symbol: String,
        val direction: SignalDirection,
        val openedAtMs: Long,
        val closedAtMs: Long?,
        val r: Double,
        val netPnlPct: Double,
        val unresolved: Boolean,
        val wasStop: Boolean,
    )

    data class ChronoArmResult(
        val armId: String,
        val trades: List<ChronoTrade>,
        /** One pick per input point (traded → realized r at close; suppressed/abstained → 0R) — paired-delta ready. */
        val picks: List<ReplayMetrics.StrategyPick>,
        val suppressionCounts: Map<String, Int>,
        val netR: Double,
        val pfExecuted: Double,
        val executedWinRatePct: Double,
        val maxDrawdownR: Double,
        val unresolvedOpenAtCutoff: Int,
        val startedFlat: Boolean = true,
    )

    private class OpenPosition(
        val pointKey: String,
        val symbol: String,
        val direction: SignalDirection,
        val sim: ReplayForwardSimulator.DirectionalSim,
        val openedAtMs: Long,
    )

    fun run(
        armId: String,
        points: List<ReplayForwardSimulator.PreparedPoint>,
        pick: (ReplayForwardSimulator.PreparedPoint) -> SignalDirection?,
        entryModel: ChronoEntryModel,
    ): ChronoArmResult {
        require(profile.reversalShadowMode) {
            "Chronological primary runs model reversals as occupancy-suppression, which mirrors " +
                "reversalShadowMode=true only. The supplied profile has it false — a flip-executing " +
                "deployment needs a different reversal model (refuse, do not silently mis-simulate)."
        }
        val ordered = points.sortedWith(compareBy({ it.signalTimeMs }, { it.symbol }, { it.pointKey }))

        val open = HashMap<String, OpenPosition>()
        val lastOpenAt = HashMap<String, Long>()
        val lastStopCloseBySymbol = HashMap<String, Instant>()
        val allStopCloses = ArrayList<Instant>()
        // Rolling loss ledger — mirrors the LIVE RiskManagerImpl exactly: findSince(now − 24h/7d)
        // with a STRICT `< -cap` threshold (calendar buckets would release a 23:59 loss at midnight).
        val closedRLedger = ArrayList<Pair<Long, Double>>() // (closedAtMs, r)
        val trades = ArrayList<ChronoTrade>()
        val picks = ArrayList<ReplayMetrics.StrategyPick>(ordered.size)
        val suppressed = LinkedHashMap<String, Int>()
        val pendingR = HashMap<String, Double>() // pointKey -> realized r, filled at close
        var cumR = 0.0
        var peakR = 0.0
        var maxDdR = 0.0

        fun count(reason: String) {
            suppressed[reason] = (suppressed[reason] ?: 0) + 1
        }

        fun settle(position: OpenPosition, closedAtMs: Long?) {
            val realized = position.sim.fullRealized
            val r = realized.rMultiple ?: 0.0
            // Stop = the STOP was TOUCHED (Sl, or Both resolved SL-first) — a resolved TP whose move is
            // smaller than fees must not feed the whipsaw state (Codex review P0).
            val touch = position.sim.fullTimed.touch
            val isStop = touch is ExitRuleBacktestRunner.Touch.Sl || touch is ExitRuleBacktestRunner.Touch.Both
            if (isStop && closedAtMs != null) {
                val at = Instant.fromEpochMilliseconds(closedAtMs)
                lastStopCloseBySymbol[position.symbol] = at
                allStopCloses += at
            }
            if (closedAtMs != null) {
                closedRLedger += closedAtMs to r
            }
            cumR += r
            if (cumR > peakR) peakR = cumR
            val dd = peakR - cumR
            if (dd > maxDdR) maxDdR = dd
            pendingR[position.pointKey] = r
            trades += ChronoTrade(
                pointKey = position.pointKey,
                symbol = position.symbol,
                direction = position.direction,
                openedAtMs = position.openedAtMs,
                closedAtMs = closedAtMs,
                r = r,
                netPnlPct = realized.netPnlPct,
                unresolved = realized.unresolved,
                wasStop = isStop,
            )
        }

        fun settleDueBy(nowMs: Long) {
            val due = open.values.filter { p -> p.sim.fullTimed.knownAtMs?.let { it <= nowMs } == true }
            for (p in due.sortedBy { it.sim.fullTimed.knownAtMs }) {
                open.remove(p.symbol)
                settle(p, p.sim.fullTimed.knownAtMs)
            }
        }

        for (point in ordered) {
            val t = point.signalTimeMs
            settleDueBy(t)

            fun zeroPick(direction: String?) = ReplayMetrics.StrategyPick(
                pointId = point.pointKey,
                symbol = point.symbol,
                utcDay = point.utcDay,
                direction = direction,
                r = 0.0,
                netPnlPct = 0.0,
                unresolved = false,
            )

            val direction = pick(point)
            if (direction == null) {
                picks += zeroPick(null)
                continue
            }
            val held = open[point.symbol]
            if (held != null) {
                if (held.direction != direction) count(Suppression.REVERSAL_SUPPRESSED) else count(Suppression.OCCUPIED)
                picks += zeroPick(null)
                continue
            }
            val lastOpen = lastOpenAt[point.symbol]
            if (lastOpen != null && t < lastOpen + profile.cooldownMinutes * MS_PER_MINUTE) {
                count(Suppression.OPEN_COOLDOWN)
                picks += zeroPick(null)
                continue
            }
            val now = Instant.fromEpochMilliseconds(t)
            if (profile.antiWhipsawEnabled) {
                val lastStop = lastStopCloseBySymbol[point.symbol]
                if (lastStop != null && AntiWhipsawPolicy.symbolStillCooling(lastStop, now, profile.whipsawCooldown)) {
                    count(Suppression.WHIPSAW_SYMBOL_COOLDOWN)
                    picks += zeroPick(null)
                    continue
                }
                val breaker = AntiWhipsawPolicy.activeClusterTail(
                    stopCloseTimes = allStopCloses,
                    now = now,
                    lookback = profile.whipsawLookback,
                    cooldown = profile.whipsawCooldown,
                    stopCountThreshold = profile.antiWhipsawStopCountThreshold,
                )
                if (breaker != null) {
                    count(Suppression.WHIPSAW_GLOBAL_BREAKER)
                    picks += zeroPick(null)
                    continue
                }
            }
            val rolling24h = closedRLedger.sumOf { (at, r) -> if (at >= t - MS_PER_DAY && at <= t) r else 0.0 }
            if (rolling24h < -profile.dailyCapR) {
                count(Suppression.DAILY_LOSS_HALT)
                picks += zeroPick(null)
                continue
            }
            val rolling7d = closedRLedger.sumOf { (at, r) -> if (at >= t - 7 * MS_PER_DAY && at <= t) r else 0.0 }
            if (rolling7d < -profile.weeklyCapR) {
                count(Suppression.WEEKLY_LOSS_HALT)
                picks += zeroPick(null)
                continue
            }
            if (point.simFor(direction) == null) {
                count(Suppression.NO_ATR)
                picks += zeroPick(null)
                continue
            }
            when (val attempt = entryModel.attempt(point, direction)) {
                is ChronoEntryResult.Abandoned -> {
                    count("${Suppression.ENTRY_ABANDONED}:${attempt.reason}")
                    picks += zeroPick(null)
                }
                is ChronoEntryResult.Filled -> {
                    open[point.symbol] = OpenPosition(point.pointKey, point.symbol, direction, attempt.sim, attempt.openedAtMs)
                    lastOpenAt[point.symbol] = attempt.openedAtMs
                    // The pick's realized r is assigned at CLOSE (pendingR); placeholder resolved below.
                    picks += ReplayMetrics.StrategyPick(
                        pointId = point.pointKey,
                        symbol = point.symbol,
                        utcDay = point.utcDay,
                        direction = direction.name,
                        r = 0.0, // patched from pendingR after the run
                        netPnlPct = 0.0,
                        unresolved = false,
                    )
                }
            }
        }

        // End of stream: settle everything still open (unresolved positions stay occupied through the
        // cutoff and settle at their mark; knownAtMs may be null on an empty tail path).
        val stillOpen = open.values.sortedBy { it.sim.fullTimed.knownAtMs ?: Long.MAX_VALUE }
        var unresolvedOpen = 0
        for (p in stillOpen) {
            if (p.sim.fullRealized.unresolved) unresolvedOpen++
            settle(p, p.sim.fullTimed.knownAtMs)
        }
        open.clear()

        // Patch traded picks with their realized close-time r (paired deltas need per-point r).
        val tradesByKey = trades.associateBy { it.pointKey }
        val finalPicks = picks.map { pk ->
            if (pk.direction == null) pk
            else {
                val tr = tradesByKey[pk.pointId]
                if (tr == null) pk else pk.copy(r = tr.r, netPnlPct = tr.netPnlPct, unresolved = tr.unresolved)
            }
        }

        val executed = trades
        val wins = executed.count { it.netPnlPct > 0.0 }
        val grossWin = executed.map { it.netPnlPct }.filter { it > 0.0 }.sum()
        val grossLoss = executed.map { it.netPnlPct }.filter { it <= 0.0 }.sum()
        val pf = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        return ChronoArmResult(
            armId = armId,
            trades = executed,
            picks = finalPicks,
            suppressionCounts = suppressed,
            netR = executed.sumOf { it.r },
            pfExecuted = pf,
            executedWinRatePct = if (executed.isNotEmpty()) wins.toDouble() / executed.size * 100.0 else 0.0,
            maxDrawdownR = maxDdR,
            unresolvedOpenAtCutoff = unresolvedOpen,
        )
    }

    companion object {
        private const val MS_PER_MINUTE = 60_000L
        private const val MS_PER_DAY = 86_400_000L
    }
}

/** Entry model abstraction: Gate B = market at the prepared open; Gate A = the maker quote/chase policy. */
internal interface ChronoEntryModel {
    fun attempt(
        point: ReplayForwardSimulator.PreparedPoint,
        direction: SignalDirection,
    ): ChronoEntryResult
}

internal sealed class ChronoEntryResult {
    data class Filled(val sim: ReplayForwardSimulator.DirectionalSim, val openedAtMs: Long) : ChronoEntryResult()
    data class Abandoned(val reason: String) : ChronoEntryResult()
}

/** Gate B's entry model: fill at the prepared next-path-candle open (the legacy taker convention). */
internal object MarketChronoEntry : ChronoEntryModel {
    override fun attempt(
        point: ReplayForwardSimulator.PreparedPoint,
        direction: SignalDirection,
    ): ChronoEntryResult {
        val sim = point.simFor(direction)
            ?: return ChronoEntryResult.Abandoned("no_atr") // unreachable: the ATR gate precedes the entry model
        return ChronoEntryResult.Filled(sim, point.entryOpenAtMs)
    }
}
