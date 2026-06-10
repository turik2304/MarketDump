package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import com.marketdump.core.coroutines.runSuspendCatching
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.logging.LoggingContext
import com.marketdump.core.model.ClosedTrade
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketRegime
import com.marketdump.core.model.Position
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.telemetry.EventType
import com.marketdump.core.model.telemetry.Severity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

private const val PRICE_MATCH_TOLERANCE = 0.003  // 0.3% — exitReason inference

/**
 * Periodic worker that attributes realized PnL to open trading decisions (ADR Phase 2a).
 *
 * Each cycle:
 *   1. Snapshot live exchange positions and portfolio equity (one REST read per cycle).
 *   2. Walk open decisions (filtered by [AppConfig.reconcileDecisionsAfter] bootstrap cutoff).
 *   3. For each decision, attribute its real close CLOSED-PNL-FIRST: fetch closed-pnl trades and pick the
 *      earliest close whose updatedTime is in `[decision.ts, nextRealizedSameSymbolOpen.ts)` (side-agnostic —
 *      Bybit closed-pnl `side` is the closing-order side). If no close yet, a live position of the decision's
 *      symbol+side keeps it open (never terminal-orphan). `Position.openedAt` (Bybit one-way `createdTime`) is
 *      STICKY — the first-ever open, not the current position's — so it is NOT used for attribution (C.P1).
 *        - Build [DecisionOutcome] with `closedAt` = exchange close time and
 *          `portfolioEquityAtClose` for portfolio-normalized loss triggers.
 *        - Enrich maxDrawdown/maxProfit from stored `MarketEvent.PriceUpdate`s.
 *        - Save outcome, flip `is_open` on the decision, feed into RiskManager for rolling-loss
 *          fallback activation.
 *   4. Orphan guard: decisions older than [AppConfig.outcomeOrphanHours] with no matching closed-pnl
 *      row AND no live position are closed with NO outcome — but only after the flat+unmatched state
 *      has persisted for [AppConfig.outcomeOrphanFlatGraceMinutes] of CONFIRMED observation: Bybit
 *      surfaces fresh closed-pnl rows seconds late, and a tick landing inside that lag dropped two
 *      real TP outcomes on 2026-06-10. Still prevents looping on rejected orders / rows that never
 *      materialise — they just take one grace period longer to give up on.
 *
 * Scope: one position per symbol-side, one outcome per Open decision, price-match-first
 * exitReason inference. Hedge mode and backfill of pre-existing stale rows are out of scope.
 */
internal class OutcomeReconciliationWorker(
    private val config: AppConfig,
    private val tradeExecutor: TradeExecutor,
    private val decisionRepo: DecisionRepository,
    private val decisionOutcomeRepo: DecisionOutcomeRepository,
    private val marketEventRepo: MarketEventRepository,
    private val riskManager: RiskManager,
    private val heartbeat: WorkerHeartbeatRegistry? = null,
    private val telemetry: TelemetryEventLogger? = null,
    // Injectable clock so tests can drive the orphan window and the flat-grace deterministically.
    private val nowProvider: () -> Instant = { Clock.System.now() },
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cycleMutex = Mutex()

    fun start() {
        if (!config.outcomeReconciliationEnabled) {
            logger.info { "Outcome reconciliation worker disabled" }
            return
        }
        logger.info {
            "Outcome reconciliation worker started (interval: ${config.outcomeReconciliationIntervalMinutes}min, " +
                "orphanHours: ${config.outcomeOrphanHours}, bootstrapCutoff: ${config.reconcileDecisionsAfter})"
        }
        // Loop 20: supervised fixed-delay boundary — a throw in withLock/delay can no longer kill it silently.
        launchFixedDelayLoop(
            scope,
            HealthWorkerNames.OUTCOME_RECONCILIATION,
            heartbeat,
            telemetry,
            intervalMillis = { config.outcomeReconciliationIntervalMinutes.minutes.inWholeMilliseconds },
        ) { cycleMutex.withLock { runCycleSafe() } }
    }

    fun stop() {
        scope.cancel()
        logger.info { "Outcome reconciliation worker stopped" }
    }

    internal suspend fun runCycleSafe() {
        heartbeat?.recordAttempt(HealthWorkerNames.OUTCOME_RECONCILIATION)
        runSuspendCatching {
            LoggingContext.withContext(LoggingContext.WORKER to HealthWorkerNames.OUTCOME_RECONCILIATION) {
                runCycle()
            }
        }.onSuccess {
            heartbeat?.recordSuccess(HealthWorkerNames.OUTCOME_RECONCILIATION)
        }.onFailure { e ->
            heartbeat?.recordFailure(HealthWorkerNames.OUTCOME_RECONCILIATION, e)
            logger.error(e) { "Outcome reconciliation cycle failed" }
        }
    }

    private suspend fun runCycle() {
        // CONFIRMED reads only: a FAILED open-positions read must NEVER look like "no positions" — that would
        // let a transient API failure orphan-close still-open decisions. null = read failed → skip the cycle.
        val livePositions = tradeExecutor.getOpenPositionsOrNull()
        if (livePositions == null) {
            logger.warn { "Open-positions read unavailable — skipping reconciliation this cycle (won't treat a failed read as flat)" }
            riskManager.recomputeLossFallbacks()
            return
        }
        val portfolioEquity = tradeExecutor.getBalance().totalEquityUsd
        val cutoff = config.reconcileDecisionsAfter
        val openDecisions = decisionRepo.findOpen(limit = 500)
            .filter { cutoff == null || it.timestamp >= cutoff }
            .filter { it is TradingDecision.OpenLong || it is TradingDecision.OpenShort }
            .sortedBy { it.timestamp } // oldest-first: an older decision claims its own close before a newer one

        // Per-cycle guard: one closed-PnL row reconciles AT MOST one decision — prevents a single close from
        // being attributed to multiple stale same-symbol open decisions.
        val usedClosedTradeKeys = HashSet<String>()
        for (decision in openDecisions) {
            reconcileDecision(decision, livePositions, portfolioEquity, usedClosedTradeKeys)
        }

        // Sliding-window losses can age out without any close firing recordOutcome —
        // re-check every cycle so stale DAILY/WEEKLY_LOSS_EXCEEDED halts self-clear.
        riskManager.recomputeLossFallbacks()
    }

    private suspend fun reconcileDecision(
        decision: TradingDecision,
        livePositions: List<Position>,
        portfolioEquity: Double,
        usedClosedTradeKeys: MutableSet<String>,
    ) {
        val side = decision.openSide() ?: return
        val symbol = decision.symbol

        // Crash-recovery: if we previously saved the outcome but died before markClosed, finish the job
        // idempotently. Done first so an outcome row always reconciles the decision regardless of live state.
        if (decisionOutcomeRepo.findByDecisionId(decision.id) != null) {
            graceByDecision.remove(decision.id)
            decisionRepo.markClosed(decision.id)
            return
        }

        val now = nowProvider()

        // (1) CLOSED-PNL FIRST — the source of truth. A real close wins even if a newer same-side position is
        // live, so an older closed decision still gets its real outcome (not shielded by a re-open). A read
        // FAILURE (exception) is NOT "no close": defer the decision rather than risk a fabricated orphan-close.
        val slackMs = (config.outcomeLookbackMinutesSlack.minutes).inWholeMilliseconds
        val sinceMs = decision.timestamp.toEpochMilliseconds() - slackMs
        val candidates = runSuspendCatching { tradeExecutor.fetchClosedTrades(symbol, sinceMs) }
            .getOrElse { e ->
                logger.warn(e) { "Closed-trades read failed for $symbol — deferring decision ${decision.id} (no orphan-close on a failed read)" }
                return
            }
        // C.P1 / Task #75: bound the match by the next REALIZED same-symbol open (open OR outcome-proven) of ANY
        // is_open status — a phantom no-fill OPEN_* (closed, outcome-less) must NOT bound. Queried here so
        // findClosedPnlMatch stays a pure function of its inputs.
        val upperBoundMs = decisionRepo.findNextPositionOpenTimestampAfter(symbol, decision.timestamp)
            ?.toEpochMilliseconds() ?: Long.MAX_VALUE
        val match = findClosedPnlMatch(decision, side, candidates, upperBoundMs, usedClosedTradeKeys)
        if (match != null) {
            // Reserve this closed-pnl row so a sibling same-symbol decision can't claim it this cycle (even if
            // we defer the write below). usedKeys is per-cycle, so a deferred decision is re-evaluated next cycle.
            usedClosedTradeKeys.add(closedTradeKey(match))
            // A real close exists — the decision is no longer flat+unmatched, even if the write below defers.
            graceByDecision.remove(decision.id)
            // Defer rather than persist portfolioEquityAtClose=0 when the balance read was unavailable.
            if (portfolioEquity <= 0.0) {
                logger.warn { "Portfolio equity unavailable (<=0) — deferring outcome for ${decision.id} until balance reads cleanly" }
                return
            }
            writeOutcome(decision, match, portfolioEquity, side)
            return
        }

        // (2) No close yet — is a position of this decision's symbol+side still live? That is the ONLY signal that
        // makes a terminal-orphan close unsafe. We deliberately do NOT consult Position.openedAt: Bybit one-way
        // position.createdTime is STICKY (it reports the FIRST-EVER open of the symbol's position, not the current
        // one's), so openedAt is unreliable for attribution. With one position per symbol+side in one-way mode,
        // symbol+side is the sound signal. closed-PnL-first already ran, so reaching here means no close (C.P1).
        val liveSameSymbolSide = livePositions.firstOrNull { it.symbol == symbol && it.side == side }

        val ageMs = now.toEpochMilliseconds() - decision.timestamp.toEpochMilliseconds()
        val pastOrphanWindow = ageMs >= (config.outcomeOrphanHours * 3_600_000.0).toLong()

        if (liveSameSymbolSide != null) {
            // (3) LIVE ORPHAN — a live position of this symbol+side exists past the window but is NOT closed.
            // NEVER fabricate an outcome and NEVER close it; keep reconciling until it actually closes (then
            // closed-pnl-first records the real outcome). A reappearing position also ends any flat-grace
            // episode — a later re-flat starts a fresh one.
            graceByDecision.remove(decision.id)
            if (pastOrphanWindow) emitStillOpenOnce(decision)
            return
        }

        // (4) TRUE ORPHAN candidate — no closed-pnl record AND no live position of this symbol+side (both
        // reads confirmed). Mark closed with NO outcome (a fabricated 0-PnL row poisons calibration) — but
        // only after the flat+unmatched state persists for the confirmed-flat grace: Bybit surfaces fresh
        // closed-pnl rows seconds late, so the first flat tick after a real fill must DEFER (the decision
        // stays open and closed-pnl-first above claims the row on a later tick).
        if (pastOrphanWindow) handleFlatUnmatchedPastWindow(decision, now)
    }

    /**
     * Flat-grace episode for a past-window branch-(4) decision: when it was FIRST seen flat+unmatched, when
     * that was last CONFIRMED, and how much confirmed-flat time accumulated. Per-process (like
     * [stillOpenLogged]) — a restart resets the episode, which only grants MORE grace, never less.
     */
    private data class GraceState(
        val firstSeenFlatAt: Instant,
        var lastConfirmedFlatAt: Instant,
        var confirmedFlatMs: Long = 0L,
    )

    private val graceByDecision = HashMap<String, GraceState>()

    /**
     * (4) TRUE ORPHAN with confirmed-flat grace. Accumulates only time between CONFIRMED flat+unmatched
     * observations, each increment clamped to 2× the reconcile interval — a read-failure outage or clock
     * step can never fast-forward the grace into an instant terminal close. `graceMinutes=0` restores the
     * legacy immediate close (env kill-switch).
     */
    private suspend fun handleFlatUnmatchedPastWindow(decision: TradingDecision, now: Instant) {
        if (config.outcomeOrphanFlatGraceMinutes == 0L) {
            markOrphanClosedNoOutcome(decision, flatForMs = 0L)
            return
        }
        val state = graceByDecision[decision.id]
        if (state == null) {
            graceByDecision[decision.id] = GraceState(firstSeenFlatAt = now, lastConfirmedFlatAt = now)
            emitFlatGraceDeferred(decision)
            return
        }
        val incrementCapMs = 2 * config.outcomeReconciliationIntervalMinutes.minutes.inWholeMilliseconds
        state.confirmedFlatMs += (now - state.lastConfirmedFlatAt).inWholeMilliseconds.coerceIn(0L, incrementCapMs)
        state.lastConfirmedFlatAt = now
        if (state.confirmedFlatMs >= config.outcomeOrphanFlatGraceMinutes.minutes.inWholeMilliseconds) {
            markOrphanClosedNoOutcome(decision, flatForMs = state.confirmedFlatMs)
        }
    }

    /** Emitted once per grace episode (episode start = map-entry creation), not per tick. */
    private fun emitFlatGraceDeferred(decision: TradingDecision) {
        logger.warn {
            "Decision ${decision.id} (${decision.symbol}) is past the ${config.outcomeOrphanHours}h orphan " +
                "window with no live position and no closed-pnl match — deferring terminal close for " +
                "${config.outcomeOrphanFlatGraceMinutes}m of confirmed-flat grace (a fresh fill's closed-pnl " +
                "row can take seconds to surface)."
        }
        telemetry?.event(
            eventType = EventType.ORPHAN_FLAT_GRACE_DEFERRED,
            severity = Severity.WARN,
            message = "Flat+unmatched past the orphan window — terminal close deferred while closed-pnl may still surface",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "orphanHours" to config.outcomeOrphanHours.toString(),
                "graceMinutes" to config.outcomeOrphanFlatGraceMinutes.toString(),
            ),
        )
    }

    /**
     * Match a closed-PnL row to [decision] WITHOUT gating on side. Bybit `/v5/position/closed-pnl` reports the
     * CLOSING-order side (a short closed by buying → "Buy" → LONG), so `side` equality would drop every real
     * match — the root cause of the dropped-outcome bug. One position per symbol-side + per-symbol fetch means
     * symbol + close-time ordering identify the close; `closedPnl` is already position-signed and
     * [writeOutcome]/[inferExitReason] use the decision's own side/entry/SL/TP, so [ClosedTrade.side] is unused
     * for correctness here (diagnostic only).
     *
     * Selection: among candidates whose CLOSE time ([ClosedTrade.updatedTime]) is at/after the decision
     * (STRICT — a close can never precede the open it belongs to) and STRICTLY BEFORE [upperBoundMs] (the next
     * REALIZED same-symbol open's timestamp — a new position opens only after the prior closed in one-way mode;
     * the caller computes it over opens of ANY is_open status that actually held a position), and whose de-dupe
     * key has not been consumed this cycle, pick the earliest close.
     */
    private fun findClosedPnlMatch(
        decision: TradingDecision,
        side: SignalDirection,
        candidates: List<ClosedTrade>,
        upperBoundMs: Long,
        usedKeys: Set<String>,
    ): ClosedTrade? {
        // STRICT lower bound: a close cannot precede the decision that opened the position, so a close whose
        // updatedTime is before this decision belongs to a PRIOR same-symbol position and must never match here.
        // (fetchClosedTrades widens its QUERY window by outcomeLookbackMinutesSlack; the match filter deliberately
        // does NOT, so a prior position's close landing inside that slack is never mis-attributed.)
        // [upperBoundMs] (next REALIZED same-symbol open; C.P1 / Task #75) bounds the window above: a re-armed
        // decision can't grab a newer decision's close even after its own ages past Bybit's 7d retention.
        val decisionMs = decision.timestamp.toEpochMilliseconds()
        val match = candidates
            .filter {
                val t = it.updatedTime.toEpochMilliseconds()
                t >= decisionMs && t < upperBoundMs && closedTradeKey(it) !in usedKeys
            }
            .minByOrNull { it.updatedTime }
        if (match != null) {
            logger.info {
                "Closed-pnl match: decision=${decision.id} symbol=${decision.symbol} decisionSide=$side " +
                    "closedPnlSide=${match.side} closedPnl=${match.closedPnlUsd} updatedTime=${match.updatedTime} " +
                    "(side gate intentionally ignored — Bybit closed-pnl side is the closing-order side)"
            }
        } else if (candidates.isNotEmpty()) {
            logger.warn {
                "No closed-pnl match for decision=${decision.id} (${decision.symbol}) despite ${candidates.size} " +
                    "candidate(s): " + candidates.joinToString { "side=${it.side},updated=${it.updatedTime},pnl=${it.closedPnlUsd}" }
            }
        }
        return match
    }

    /** Stable de-dupe key for a closed-PnL row: Bybit's closing-order [ClosedTrade.orderId] when present, else a content key. */
    private fun closedTradeKey(t: ClosedTrade): String =
        t.orderId ?: "${t.symbol}:${t.createdTime.toEpochMilliseconds()}:${t.updatedTime.toEpochMilliseconds()}:" +
            "${t.closedPnlUsd}:${t.closedSize}:${t.avgEntryPrice}:${t.avgExitPrice}"

    private suspend fun writeOutcome(
        decision: TradingDecision,
        trade: ClosedTrade,
        portfolioEquity: Double,
        side: SignalDirection,
    ) {
        val entryPrice = decision.entryPriceOrZero()
        val notional = entryPrice * trade.closedSize
        val pnlPercent = if (notional > 0) trade.closedPnlUsd / notional * 100 else 0.0
        val duration = trade.updatedTime - decision.timestamp
        val (maxDrawdown, maxProfit) = intraTradeExtrema(
            symbol = decision.symbol,
            side = side,
            entryPrice = entryPrice,
            from = decision.timestamp,
            to = trade.updatedTime,
        )
        val exitReason = inferExitReason(decision, trade)

        val outcome = DecisionOutcome(
            decisionId = decision.id,
            tradingMode = decision.tradingMode,
            autonomyPhase = decision.autonomyPhase,
            entryPrice = entryPrice,
            exitPrice = trade.avgExitPrice,
            pnlAbsolute = trade.closedPnlUsd,
            pnlPercent = pnlPercent,
            duration = duration,
            maxDrawdown = maxDrawdown,
            maxProfit = maxProfit,
            exitReason = exitReason,
            marketConditions = "",
            closedAt = trade.updatedTime,
            portfolioEquityAtClose = portfolioEquity,
            currentRegime = MarketRegime.UNKNOWN,
            signalTypes = decision.triggeringSignalIds,
        )
        decisionOutcomeRepo.save(outcome)
        decisionRepo.markClosed(decision.id)
        riskManager.recordOutcome(outcome)
        telemetry?.event(
            eventType = EventType.OUTCOME_RECONCILED,
            severity = Severity.INFO,
            message = "Decision outcome reconciled",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "pnlPercent" to "%.4f".format(pnlPercent),
                "exitReason" to exitReason.name,
                "durationSeconds" to duration.inWholeSeconds.toString(),
            ),
        )
    }

    /** Decisions already logged as still-open past the window — avoids per-cycle ORPHAN_STILL_OPEN spam (per process). */
    private val stillOpenLogged = HashSet<String>()

    /**
     * (3) LIVE ORPHAN: a position still open past the orphan window. Telemetry only — NO outcome, NO close —
     * emitted once per decision so a long-lived position doesn't spam every reconciliation cycle.
     */
    private fun emitStillOpenOnce(decision: TradingDecision) {
        if (!stillOpenLogged.add(decision.id)) return
        logger.warn {
            "Decision ${decision.id} (${decision.symbol}) is past the ${config.outcomeOrphanHours}h orphan " +
                "window but STILL OPEN on the exchange (a live ${decision.symbol} position of this side exists) — " +
                "leaving open, no outcome written; it will capture via closed-pnl-first when it actually closes."
        }
        telemetry?.event(
            eventType = EventType.ORPHAN_STILL_OPEN,
            severity = Severity.WARN,
            message = "Decision past orphan window but still OPEN on the exchange — not closed, no outcome",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "orphanHours" to config.outcomeOrphanHours.toString(),
            ),
        )
    }

    /**
     * (4) TRUE ORPHAN: no closed-pnl record AND no live position. Mark the decision closed but write NO
     * DecisionOutcome — fabricating a 0-PnL UNKNOWN row poisons self-calibration and hides the real (unknown)
     * result. The decision simply has no outcome, which is honest.
     */
    private suspend fun markOrphanClosedNoOutcome(decision: TradingDecision, flatForMs: Long) {
        logger.warn {
            "Orphan decision ${decision.id} (${decision.symbol}) — no closed-pnl match and no live position " +
                "after ${config.outcomeOrphanHours}h (flat for ${flatForMs / 60_000L}m of confirmed grace). " +
                "Marking closed with NO outcome."
        }
        telemetry?.event(
            eventType = EventType.ORPHAN_MARKED_CLOSED_NO_OUTCOME,
            severity = Severity.WARN,
            message = "Orphan decision marked closed with no outcome — no closed-pnl match and no live position",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "orphanHours" to config.outcomeOrphanHours.toString(),
                "flatForMinutes" to (flatForMs / 60_000L).toString(),
            ),
        )
        decisionRepo.markClosed(decision.id)
        stillOpenLogged.remove(decision.id)
        graceByDecision.remove(decision.id)
    }

    private suspend fun inferExitReason(
        decision: TradingDecision,
        trade: ClosedTrade,
    ): ExitReason {
        val entryPrice = decision.entryPriceOrZero()
        if (entryPrice > 0) {
            val stopLoss = decision.stopLossOrZero()
            if (stopLoss > 0 && withinTolerance(trade.avgExitPrice, stopLoss, entryPrice)) {
                return ExitReason.STOP_LOSS
            }
            val target = decision.targetPriceOrZero()
            if (target > 0 && withinTolerance(trade.avgExitPrice, target, entryPrice)) {
                return ExitReason.TAKE_PROFIT
            }
        }
        if (decisionRepo.findLatestCloseForOriginalDecision(decision.id) != null) {
            return ExitReason.SIGNAL_REVERSAL
        }
        return ExitReason.UNKNOWN
    }

    private fun withinTolerance(actual: Double, target: Double, basis: Double): Boolean =
        basis > 0 && abs(actual - target) / basis <= PRICE_MATCH_TOLERANCE

    private suspend fun intraTradeExtrema(
        symbol: String,
        side: SignalDirection,
        entryPrice: Double,
        from: Instant,
        to: Instant,
    ): Pair<Double, Double> {
        if (entryPrice <= 0 || to <= from) return 0.0 to 0.0
        val events = marketEventRepo.findBetween(symbol, from, to)
        val prices = events
            .filterIsInstance<MarketEvent.PriceUpdate>()
            .map { it.price }
            .filter { it > 0 }
        if (prices.isEmpty()) return 0.0 to 0.0
        val min = prices.min()
        val max = prices.max()
        return when (side) {
            SignalDirection.LONG -> {
                val maxDd = (min - entryPrice) / entryPrice * 100   // worst, negative
                val maxP = (max - entryPrice) / entryPrice * 100    // best, positive
                maxDd to maxP
            }
            SignalDirection.SHORT -> {
                val maxDd = (entryPrice - max) / entryPrice * 100
                val maxP = (entryPrice - min) / entryPrice * 100
                maxDd to maxP
            }
            SignalDirection.NEUTRAL -> 0.0 to 0.0
        }
    }
}

private fun TradingDecision.openSide(): SignalDirection? = when (this) {
    is TradingDecision.OpenLong -> SignalDirection.LONG
    is TradingDecision.OpenShort -> SignalDirection.SHORT
    else -> null
}

private fun TradingDecision.entryPriceOrZero(): Double = when (this) {
    is TradingDecision.OpenLong -> entryPrice
    is TradingDecision.OpenShort -> entryPrice
    else -> 0.0
}

private fun TradingDecision.stopLossOrZero(): Double = when (this) {
    is TradingDecision.OpenLong -> stopLossPrice
    is TradingDecision.OpenShort -> stopLossPrice
    else -> 0.0
}

private fun TradingDecision.targetPriceOrZero(): Double = when (this) {
    is TradingDecision.OpenLong -> targetPrice
    is TradingDecision.OpenShort -> targetPrice
    else -> 0.0
}
