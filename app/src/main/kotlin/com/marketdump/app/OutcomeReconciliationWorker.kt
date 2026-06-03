package com.marketdump.app

import com.marketdump.app.logging.TelemetryEventLogger
import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
 *   3. For each decision whose position is no longer live (matched via `openedAt <= timestamp`
 *      so a newer re-open doesn't shield older decisions):
 *        - Fetch closed-pnl trades from the exchange; pick the earliest-after-decision match.
 *        - Build [DecisionOutcome] with `closedAt` = exchange close time and
 *          `portfolioEquityAtClose` for portfolio-normalized loss triggers.
 *        - Enrich maxDrawdown/maxProfit from stored `MarketEvent.PriceUpdate`s.
 *        - Save outcome, flip `is_open` on the decision, feed into RiskManager for rolling-loss
 *          fallback activation.
 *   4. Orphan guard: decisions older than [AppConfig.outcomeOrphanHours] with no matching
 *      closed-pnl row are closed as `UNKNOWN` — prevents the reconciler from looping on
 *      rejected orders or closed-pnl rows that never materialise.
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
        scope.launch {
            while (isActive) {
                cycleMutex.withLock { runCycleSafe() }
                delay(config.outcomeReconciliationIntervalMinutes.minutes)
            }
        }
    }

    fun stop() {
        scope.cancel()
        logger.info { "Outcome reconciliation worker stopped" }
    }

    internal suspend fun runCycleSafe() {
        heartbeat?.recordAttempt(HealthWorkerNames.OUTCOME_RECONCILIATION)
        try {
            LoggingContext.withContext(LoggingContext.WORKER to HealthWorkerNames.OUTCOME_RECONCILIATION) {
                runCycle()
            }
            heartbeat?.recordSuccess(HealthWorkerNames.OUTCOME_RECONCILIATION)
        } catch (e: Exception) {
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
            reconcileDecision(decision, livePositions, portfolioEquity, openDecisions, usedClosedTradeKeys)
        }

        // Sliding-window losses can age out without any close firing recordOutcome —
        // re-check every cycle so stale DAILY/WEEKLY_LOSS_EXCEEDED halts self-clear.
        riskManager.recomputeLossFallbacks()
    }

    private suspend fun reconcileDecision(
        decision: TradingDecision,
        livePositions: List<Position>,
        portfolioEquity: Double,
        openDecisions: List<TradingDecision>,
        usedClosedTradeKeys: MutableSet<String>,
    ) {
        val side = decision.openSide() ?: return
        val symbol = decision.symbol

        // Crash-recovery: if we previously saved the outcome but died before markClosed, finish the job
        // idempotently. Done first so an outcome row always reconciles the decision regardless of live state.
        if (decisionOutcomeRepo.findByDecisionId(decision.id) != null) {
            decisionRepo.markClosed(decision.id)
            return
        }

        val now = Clock.System.now()

        // (1) CLOSED-PNL FIRST — the source of truth. A real close wins even if a newer same-side position is
        // live, so an older closed decision still gets its real outcome (not shielded by a re-open). A read
        // FAILURE (exception) is NOT "no close": defer the decision rather than risk a fabricated orphan-close.
        val slackMs = (config.outcomeLookbackMinutesSlack.minutes).inWholeMilliseconds
        val sinceMs = decision.timestamp.toEpochMilliseconds() - slackMs
        val candidates = try {
            tradeExecutor.fetchClosedTrades(symbol, sinceMs)
        } catch (e: Exception) {
            logger.warn(e) { "Closed-trades read failed for $symbol — deferring decision ${decision.id} (no orphan-close on a failed read)" }
            return
        }
        val match = findClosedPnlMatch(decision, side, candidates, openDecisions, usedClosedTradeKeys)
        if (match != null) {
            // Reserve this closed-pnl row so a sibling same-symbol decision can't claim it this cycle (even if
            // we defer the write below). usedKeys is per-cycle, so a deferred decision is re-evaluated next cycle.
            usedClosedTradeKeys.add(closedTradeKey(match))
            // Defer rather than persist portfolioEquityAtClose=0 when the balance read was unavailable.
            if (portfolioEquity <= 0.0) {
                logger.warn { "Portfolio equity unavailable (<=0) — deferring outcome for ${decision.id} until balance reads cleanly" }
                return
            }
            writeOutcome(decision, match, portfolioEquity, side)
            return
        }

        // (2) No close yet — is the position still live? Two checks with DIFFERENT jobs:
        //  - attributableLive (symbol+side AND openedAt at/after decision − grace): the ATTRIBUTION match — "this
        //    decision's own fresh fill" — the grace absorbs the fill landing a moment after the decision + skew.
        //  - sameSymbolSideLive (symbol+side ONLY): the terminal-close SAFETY guard. A live same-symbol-side
        //    position is NEVER a true orphan even if it opened well BEFORE the decision (e.g. this OPEN_SHORT
        //    ADDED to a pre-existing aggregated one-way position whose createdTime predates the decision). The old
        //    guard used only the openedAt-grace match and terminal-closed a live decision whose position was older
        //    than the grace (C.P0‴). closed-PnL-first already recorded any real close, so reaching here = no close.
        val graceFloor = decision.timestamp - config.outcomePositionMatchGraceMinutes.minutes
        val attributableLive = livePositions.firstOrNull { pos ->
            pos.symbol == symbol && pos.side == side &&
                (pos.openedAt == null || pos.openedAt!! >= graceFloor)
        }
        val sameSymbolSideLive = livePositions.firstOrNull { it.symbol == symbol && it.side == side }
        val liveForTerminalGuard = attributableLive ?: sameSymbolSideLive

        val ageMs = now.toEpochMilliseconds() - decision.timestamp.toEpochMilliseconds()
        val pastOrphanWindow = ageMs >= (config.outcomeOrphanHours * 3_600_000.0).toLong()

        if (liveForTerminalGuard != null) {
            // (3) LIVE ORPHAN — a live position of this symbol+side exists past the window but is NOT closed.
            // NEVER fabricate an outcome and NEVER close it; keep reconciling until it actually closes (then
            // closed-pnl-first records the real outcome). aggregatedOlderPosition marks the case where only the
            // broader symbol+side match held (an older/aggregated position) — observability of one-way aggregation.
            if (pastOrphanWindow) emitStillOpenOnce(decision, aggregatedOlderPosition = attributableLive == null)
            return
        }

        // (4) TRUE ORPHAN — no closed-pnl record AND no live position of this symbol+side (both reads confirmed).
        // Mark the decision closed but write NO outcome — a fabricated 0-PnL UNKNOWN row poisons calibration.
        if (pastOrphanWindow) markOrphanClosedNoOutcome(decision)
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
     * (STRICT — a close can never precede the open it belongs to) and STRICTLY BEFORE the next same-symbol
     * open decision's timestamp (an exclusive upper bound — a new position opens only after the prior closed
     * in one-way mode), and whose de-dupe key has not been consumed this cycle, pick the earliest close.
     */
    private fun findClosedPnlMatch(
        decision: TradingDecision,
        side: SignalDirection,
        candidates: List<ClosedTrade>,
        openDecisions: List<TradingDecision>,
        usedKeys: Set<String>,
    ): ClosedTrade? {
        // STRICT lower bound: a close cannot precede the decision that opened the position, so a close whose
        // updatedTime is before this decision belongs to a PRIOR same-symbol position and must never match here.
        // (fetchClosedTrades widens its QUERY window by outcomeLookbackMinutesSlack; the match filter deliberately
        // does NOT, so a prior position's close landing inside that slack is never mis-attributed.)
        val decisionMs = decision.timestamp.toEpochMilliseconds()
        // Exclusive upper bound: the next same-symbol OPEN decision's timestamp (a new position opens only after
        // the prior one closed, in one-way mode). Residual (accepted): this sees only currently-OPEN decisions, so
        // a decision RE-ARMED for retro-capture after a newer same-symbol decision was already reconciled+closed
        // gets MAX here — safe while this decision's OWN close still exists (earliest-after selects it; Bybit
        // retains closed-pnl 7d). A full fix would need the next same-symbol decision of ANY status.
        val upperBoundMs = openDecisions
            .filter { it.symbol == decision.symbol && it.timestamp > decision.timestamp }
            .minByOrNull { it.timestamp }
            ?.timestamp?.toEpochMilliseconds()
            ?: Long.MAX_VALUE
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
    private fun emitStillOpenOnce(decision: TradingDecision, aggregatedOlderPosition: Boolean = false) {
        if (!stillOpenLogged.add(decision.id)) return
        val aggregatedNote = if (aggregatedOlderPosition) {
            " (live same-symbol-side position opened BEFORE the attribution grace — aggregated/added-to position)"
        } else {
            ""
        }
        logger.warn {
            "Decision ${decision.id} (${decision.symbol}) is past the ${config.outcomeOrphanHours}h orphan " +
                "window but STILL OPEN on the exchange — leaving open, no outcome written.$aggregatedNote"
        }
        telemetry?.event(
            eventType = EventType.ORPHAN_STILL_OPEN,
            severity = Severity.WARN,
            message = "Decision past orphan window but still OPEN on the exchange — not closed, no outcome",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "orphanHours" to config.outcomeOrphanHours.toString(),
                "aggregatedOlderPosition" to aggregatedOlderPosition.toString(),
            ),
        )
    }

    /**
     * (4) TRUE ORPHAN: no closed-pnl record AND no live position. Mark the decision closed but write NO
     * DecisionOutcome — fabricating a 0-PnL UNKNOWN row poisons self-calibration and hides the real (unknown)
     * result. The decision simply has no outcome, which is honest.
     */
    private suspend fun markOrphanClosedNoOutcome(decision: TradingDecision) {
        logger.warn {
            "Orphan decision ${decision.id} (${decision.symbol}) — no closed-pnl match and no live position " +
                "after ${config.outcomeOrphanHours}h. Marking closed with NO outcome."
        }
        telemetry?.event(
            eventType = EventType.ORPHAN_MARKED_CLOSED_NO_OUTCOME,
            severity = Severity.WARN,
            message = "Orphan decision marked closed with no outcome — no closed-pnl match and no live position",
            attrs = mapOf(
                "decisionId" to decision.id,
                "symbol" to decision.symbol,
                "orphanHours" to config.outcomeOrphanHours.toString(),
            ),
        )
        decisionRepo.markClosed(decision.id)
        stillOpenLogged.remove(decision.id)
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
