package com.marketdump.app

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.TradeExecutor
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.ClosedTrade
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExecutionResult
import com.marketdump.core.model.ExecutionStatus
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.TradingMode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class OutcomeReconciliationWorkerTest {

    private class FakeTradeExecutor(
        val positions: List<Position> = emptyList(),
        val balanceUsd: Double = 10_000.0,
        val closedTrades: Map<String, List<ClosedTrade>> = emptyMap(),
        val positionsReadFails: Boolean = false,
        val closedReadFails: Boolean = false,
    ) : TradeExecutor {
        override suspend fun openPosition(decision: TradingDecision): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun closePosition(positionId: String, reason: String): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setStopLoss(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun setTakeProfit(symbol: String, price: Double): ExecutionResult =
            ExecutionResult(status = ExecutionStatus.ACCEPTED)
        override suspend fun getOpenPositions(): List<Position> = positions
        // null = read FAILED (transient API error), distinct from an empty (confirmed-flat) account.
        override suspend fun getOpenPositionsOrNull(): List<Position>? = if (positionsReadFails) null else positions
        override suspend fun getBalance(): PortfolioBalance = PortfolioBalance(
            totalEquityUsd = balanceUsd,
            availableBalanceUsd = balanceUsd,
        )
        override suspend fun fetchClosedTrades(symbol: String, sinceMs: Long): List<ClosedTrade> {
            if (closedReadFails) throw RuntimeException("simulated closed-pnl read failure")
            return closedTrades[symbol].orEmpty()
        }
    }

    private class FakeDecisionRepo(
        openDecisions: List<TradingDecision> = emptyList(),
        private val closeForOriginal: Map<String, TradingDecision> = emptyMap(),
        // C.P1: same-symbol opens that are CLOSED but outcome-proven (have a DecisionOutcome). Together with the
        // currently-open `open` list they are the "realized" opens that bound closed-pnl attribution.
        private val outcomeProvenDecisions: List<TradingDecision> = emptyList(),
        // C.P1: CLOSED same-symbol OPEN_* rows with NO outcome (failed/no-fill "phantom" opens). They EXIST in the
        // table but are NOT realized, so they must NEVER bound — modeled so the phantom regression isn't vacuous.
        private val phantomDecisions: List<TradingDecision> = emptyList(),
    ) : DecisionRepository {
        private val open = openDecisions.toMutableList()
        val closedIds = mutableListOf<String>()
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = open.firstOrNull { it.id == id }
        override suspend fun findOpen(limit: Int): List<TradingDecision> = open.toList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? =
            open.firstOrNull { it.symbol == symbol }
        override suspend fun markClosed(decisionId: String) {
            closedIds.add(decisionId)
            open.removeAll { it.id == decisionId }
        }
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? =
            closeForOriginal[originalDecisionId]
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? {
            // Mirror the Exposed impl: scan ALL same-symbol OPEN_* rows (open + closed) but bound only on the
            // REALIZED ones — currently open (`open`, i.e. is_open=true) OR outcome-proven. Phantoms are scanned
            // yet excluded by the realizedIds filter, exactly as the real `is_open OR EXISTS(outcome)` query does.
            val realizedIds = (open.map { it.id } + outcomeProvenDecisions.map { it.id }).toSet()
            return (open + outcomeProvenDecisions + phantomDecisions)
                .filter {
                    (it is TradingDecision.OpenLong || it is TradingDecision.OpenShort) &&
                        it.symbol == symbol && it.timestamp > after && it.id in realizedIds
                }
                .minByOrNull { it.timestamp }
                ?.timestamp
        }
    }

    private class FakeOutcomeRepo(
        private val preExisting: Map<String, DecisionOutcome> = emptyMap(),
    ) : DecisionOutcomeRepository {
        val saved = mutableListOf<DecisionOutcome>()
        override suspend fun save(outcome: DecisionOutcome) {
            saved.add(outcome)
        }
        override suspend fun findByDecisionId(decisionId: String): DecisionOutcome? =
            preExisting[decisionId] ?: saved.firstOrNull { it.decisionId == decisionId }
        override suspend fun findSince(since: Instant): List<DecisionOutcome> =
            saved.filter { it.closedAt >= since }
        override suspend fun findEligibleForCalibration(
            windowStart: Instant,
            windowEnd: Instant,
            cutoff: Instant?,
        ): List<DecisionOutcome> = emptyList()
    }

    private class FakeMarketEventRepo(
        private val events: List<MarketEvent> = emptyList(),
    ) : MarketEventRepository {
        override suspend fun save(event: MarketEvent) = Unit
        override suspend fun saveAll(events: List<MarketEvent>) = Unit
        override suspend fun findRecent(symbol: String?, limit: Int): List<MarketEvent> = events
        override suspend fun findRecentByType(
            symbol: String,
            eventType: MarketEventType,
            limit: Int,
        ): List<MarketEvent> = events.filter { it.matchesType(eventType) }.take(limit)
        override suspend fun findBetween(
            symbol: String,
            from: Instant,
            to: Instant,
            limit: Int,
        ): List<MarketEvent> = events.filter { it.timestamp in from..to }
    }

    private class RecordingRiskManager : RiskManager {
        val recorded = mutableListOf<DecisionOutcome>()
        override suspend fun assess(
            decision: ProposedDecision,
            portfolioBalance: PortfolioBalance,
            openPositions: List<Position>,
        ): RiskAssessment = RiskAssessment(
            approved = true,
            riskScore = 0.0,
            level = RiskLevel.LOW,
        )
        override suspend fun recordOutcome(outcome: DecisionOutcome) {
            recorded.add(outcome)
        }
        var recomputeCalls = 0
        override suspend fun recomputeLossFallbacks() {
            recomputeCalls++
        }
        override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean = true
        override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) = Unit
        override suspend fun deactivateFallback(trigger: FallbackTrigger) = Unit
        override suspend fun activeFallbackStates(): List<FallbackState> = emptyList()
        override suspend fun isEligibleAsset(symbol: String): Boolean = true
        override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double = 0.0
        override suspend fun isInCooldown(symbol: String): Boolean = false
        override suspend fun setCooldown(symbol: String) = Unit
    }

    private fun openLong(
        id: String = "d1",
        symbol: String = "BTCUSDT",
        timestamp: Instant = Clock.System.now() - 10.minutes,
        entryPrice: Double = 100.0,
        stopLossPrice: Double = 95.0,
        targetPrice: Double = 110.0,
    ) = TradingDecision.OpenLong(
        id = id,
        timestamp = timestamp,
        symbol = symbol,
        rationale = "test",
        consensusScore = 1.0,
        riskScore = 0.1,
        triggeringSignalIds = listOf("STUB"),
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
        tradingMode = TradingMode.PAPER,
        entryPrice = entryPrice,
        targetPrice = targetPrice,
        stopLossPrice = stopLossPrice,
        positionSizePercent = 5.0,
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun openShort(
        id: String = "s1",
        symbol: String = "BTCUSDT",
        timestamp: Instant = Clock.System.now() - 10.minutes,
        entryPrice: Double = 100.0,
        stopLossPrice: Double = 105.0,
        targetPrice: Double = 90.0,
    ) = TradingDecision.OpenShort(
        id = id,
        timestamp = timestamp,
        symbol = symbol,
        rationale = "test",
        consensusScore = 1.0,
        riskScore = 0.1,
        triggeringSignalIds = listOf("STUB"),
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
        tradingMode = TradingMode.PAPER,
        entryPrice = entryPrice,
        targetPrice = targetPrice,
        stopLossPrice = stopLossPrice,
        positionSizePercent = 5.0,
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun livePosition(
        symbol: String = "BTCUSDT",
        side: SignalDirection = SignalDirection.LONG,
        openedAt: Instant? = null,
    ) = Position(
        symbol = symbol,
        side = side,
        size = 0.1,
        entryPrice = 100.0,
        markPrice = 100.0,
        positionId = "${symbol}_$side",
        openedAt = openedAt,
    )

    private fun closedTrade(
        symbol: String = "BTCUSDT",
        side: SignalDirection = SignalDirection.LONG,
        avgExitPrice: Double = 105.0,
        closedPnlUsd: Double = 50.0,
        createdTime: Instant = Clock.System.now() - 2.minutes,
        updatedTime: Instant = Clock.System.now() - 1.minutes,
        orderId: String? = null,
    ) = ClosedTrade(
        symbol = symbol,
        side = side,
        avgEntryPrice = 100.0,
        avgExitPrice = avgExitPrice,
        closedSize = 0.1,
        closedPnlUsd = closedPnlUsd,
        createdTime = createdTime,
        updatedTime = updatedTime,
        execType = "Trade",
        orderLinkId = null,
        orderId = orderId,
    )

    private fun worker(
        executor: TradeExecutor = FakeTradeExecutor(),
        decisionRepo: DecisionRepository = FakeDecisionRepo(),
        outcomeRepo: DecisionOutcomeRepository = FakeOutcomeRepo(),
        eventRepo: MarketEventRepository = FakeMarketEventRepo(),
        risk: RiskManager = RecordingRiskManager(),
        config: AppConfig = AppConfig(outcomeOrphanHours = 6.0),
    ) = OutcomeReconciliationWorker(config, executor, decisionRepo, outcomeRepo, eventRepo, risk)

    @Test
    fun `closed SHORT records outcome even though closed-pnl side is the closing side (Buy maps to LONG)`() = runTest {
        // C.P0″ regression (the exact prod bug): Bybit /v5/position/closed-pnl `side` is the CLOSING-order side.
        // A SHORT is closed by BUYING → side="Buy" → toDirection → LONG. The match must NOT gate on side equality,
        // or every real outcome is dropped (decisions f7f938f1/7b9b4824 stayed is_open=true with 0 outcomes).
        val decision = openShort()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val risk = RecordingRiskManager()
        val trade = closedTrade(
            side = SignalDirection.LONG, // closing a SHORT = Buy = LONG (the real Bybit closed-pnl payload)
            avgExitPrice = 90.2,
            closedPnlUsd = 40.0,
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 30.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes, risk = risk).runCycleSafe()
        assertEquals(1, outcomes.saved.size, "closing-side closed-pnl must still match once the side gate is removed")
        assertEquals(1, repo.closedIds.size)
        assertEquals(40.0, risk.recorded.single().pnlAbsolute)
    }

    @Test
    fun `closed LONG records outcome even though closed-pnl side is the closing side (Sell maps to SHORT)`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            side = SignalDirection.SHORT, // closing a LONG = Sell = SHORT
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 30.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(1, outcomes.saved.size, "side gate removed: a long closed by selling still matches")
    }

    @Test
    fun `match uses updatedTime so a trade created before the decision but closed after still matches`() = runTest {
        // The match keys on the CLOSE time (updatedTime), not createdTime: a position whose closed-pnl createdTime
        // predates the decision row must still match as long as it CLOSED after the decision opened.
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            createdTime = decision.timestamp - 5.minutes, // before the decision timestamp (old createdTime gate would drop it)
            updatedTime = decision.timestamp + 30.seconds, // but closed after — matches on updatedTime
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(1, outcomes.saved.size)
    }

    @Test
    fun `two stale same-symbol decisions consume distinct closed-pnl rows (no double-attribution)`() = runTest {
        // Oldest-first + per-cycle used-set + exclusive upper bound: each decision gets its OWN close, and one
        // close is never attributed to two decisions. Passed unsorted to prove runCycle sorts oldest-first.
        val now = Clock.System.now()
        val older = openLong(id = "older", timestamp = now - 3.hours)
        val newer = openLong(id = "newer", timestamp = now - 1.hours)
        val repo = FakeDecisionRepo(listOf(newer, older))
        val outcomes = FakeOutcomeRepo()
        val risk = RecordingRiskManager()
        // One-way mode: older's position closed before newer opened; newer's closed after.
        val olderClose = closedTrade(
            side = SignalDirection.SHORT, orderId = "close-older", closedPnlUsd = 11.0,
            createdTime = older.timestamp + 1.minutes, updatedTime = older.timestamp + 2.minutes,
        )
        val newerClose = closedTrade(
            side = SignalDirection.SHORT, orderId = "close-newer", closedPnlUsd = 22.0,
            createdTime = newer.timestamp + 1.minutes, updatedTime = newer.timestamp + 2.minutes,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(newerClose, olderClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes, risk = risk).runCycleSafe()
        assertEquals(2, outcomes.saved.size, "each decision gets its own distinct close")
        val byDecision = outcomes.saved.associateBy { it.decisionId }
        assertEquals(11.0, byDecision["older"]?.pnlAbsolute, "oldest decision ↔ earliest close")
        assertEquals(22.0, byDecision["newer"]?.pnlAbsolute, "newer decision ↔ later close")
    }

    @Test
    fun `a prior position close before the decision is not matched (strict lower bound)`() = runTest {
        // P2 hardening: a closed-pnl row whose CLOSE time is before this decision opened belongs to a PRIOR
        // same-symbol position and must never be attributed here — not even if it lands within the fetch slack.
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val priorClose = closedTrade(
            createdTime = decision.timestamp - 5.minutes,
            updatedTime = decision.timestamp - 1.minutes, // closed BEFORE this decision opened
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(priorClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "a close before the decision must not be matched")
        assertTrue(repo.closedIds.isEmpty(), "the decision stays open")
    }

    @Test
    fun `live same-symbol-side position skips reconciliation`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(
            positions = listOf(livePosition(openedAt = decision.timestamp - 1.minutes)),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty())
        assertTrue(repo.closedIds.isEmpty())
    }

    @Test
    fun `closed position with matching trade records outcome and flips isOpen`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val risk = RecordingRiskManager()
        val trade = closedTrade(
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 30.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes, risk = risk).runCycleSafe()
        assertEquals(1, outcomes.saved.size)
        assertEquals(1, repo.closedIds.size)
        assertEquals("d1", repo.closedIds.first())
        assertEquals(1, risk.recorded.size)
        assertEquals(50.0, risk.recorded.first().pnlAbsolute)
    }

    @Test
    fun `closed position with no matching trade does nothing and leaves open`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to emptyList()))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty())
        assertTrue(repo.closedIds.isEmpty())
    }

    @Test
    fun `close decision linked yields SIGNAL_REVERSAL when prices dont match SL or TP`() = runTest {
        val decision = openLong()
        val closeDecision = TradingDecision.CloseLong(
            id = "c1",
            timestamp = decision.timestamp + 1.minutes,
            symbol = "BTCUSDT",
            rationale = "reversal",
            consensusScore = 1.0,
            riskScore = 0.0,
            exitPrice = 102.5,
            originalDecisionId = decision.id,
            positionId = "BTCUSDT_LONG",
        )
        val repo = FakeDecisionRepo(
            openDecisions = listOf(decision),
            closeForOriginal = mapOf(decision.id to closeDecision),
        )
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            avgExitPrice = 102.5, // far from SL=95 and TP=110
            createdTime = decision.timestamp + 2.minutes,
            updatedTime = decision.timestamp + 3.minutes,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(ExitReason.SIGNAL_REVERSAL, outcomes.saved.single().exitReason)
    }

    @Test
    fun `exit near stop loss yields STOP_LOSS`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            avgExitPrice = 95.1,
            closedPnlUsd = -25.0,
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 2.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(ExitReason.STOP_LOSS, outcomes.saved.single().exitReason)
    }

    @Test
    fun `exit near take profit yields TAKE_PROFIT`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            avgExitPrice = 110.2,
            closedPnlUsd = 100.0,
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 2.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(ExitReason.TAKE_PROFIT, outcomes.saved.single().exitReason)
    }

    @Test
    fun `exit far from SL and TP without linked Close yields UNKNOWN`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            avgExitPrice = 102.5,
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 2.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertEquals(ExitReason.UNKNOWN, outcomes.saved.single().exitReason)
    }

    @Test
    fun `true orphan (no live position, no closed trade) is marked closed with NO outcome`() = runTest {
        // C.P0′: a fabricated 0-PnL UNKNOWN outcome poisons calibration. A true orphan is closed with no row.
        val oldDecision = openLong(timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to emptyList())) // no live position, no close
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "true orphan must NOT fabricate a 0-PnL outcome")
        assertEquals(1, repo.closedIds.size, "but the decision is still marked closed")
    }

    @Test
    fun `live position still open past the orphan window is left open with NO outcome`() = runTest {
        // The wedge regression: a live same-symbol-side position past the orphan window must stay open. (openedAt
        // is no longer consulted — C.P1 — but this still pins "a live position ⇒ never orphan-close".)
        val oldDecision = openLong(timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(
            positions = listOf(livePosition(openedAt = oldDecision.timestamp + 5.seconds)),
            closedTrades = mapOf("BTCUSDT" to emptyList()),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "a still-open position must not get a fabricated outcome")
        assertTrue(repo.closedIds.isEmpty(), "a still-open position must NOT be orphan-closed")
    }

    @Test
    fun `older (sticky-createdTime) live position past orphan window is left open`() = runTest {
        // C.P0‴ repro (fd8005ed) / C.P1: a live same-symbol-side position whose Bybit openedAt (createdTime) is
        // OLDER than the decision must NOT be terminal-closed. createdTime is sticky (the first-ever open, not the
        // current position's), so it is no longer consulted at all — symbol+side liveness alone keeps it open.
        val oldDecision = openShort(symbol = "ETHUSDT", timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(
            positions = listOf(
                livePosition(
                    symbol = "ETHUSDT",
                    side = SignalDirection.SHORT,
                    openedAt = oldDecision.timestamp - 30.minutes, // OLDER than the decision (sticky createdTime) — no longer consulted
                ),
            ),
            closedTrades = mapOf("ETHUSDT" to emptyList()),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "an older/aggregated live position must not get a fabricated outcome")
        assertTrue(repo.closedIds.isEmpty(), "a live same-symbol-side position must NOT be terminal-closed, even older than the grace")
    }

    @Test
    fun `opposite-side live position still marks a true orphan`() = runTest {
        // The guard is symbol AND side: a live OPPOSITE-side position (LONG while the decision was SHORT) is NOT
        // this decision's position, so the short decision is still a genuine true orphan. Guards against a future
        // accidental symbol-only guard.
        val oldDecision = openShort(symbol = "ETHUSDT", timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(
            positions = listOf(
                livePosition(symbol = "ETHUSDT", side = SignalDirection.LONG, openedAt = oldDecision.timestamp + 5.seconds),
            ),
            closedTrades = mapOf("ETHUSDT" to emptyList()),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "no fabricated outcome for a true orphan")
        assertEquals(1, repo.closedIds.size, "opposite-side live position is not this decision's — still a true orphan")
    }

    @Test
    fun `closed trade is recorded even when a newer same-side position is live`() = runTest {
        // Closed-PnL-first: an older decision's real close is recorded, not shielded by a newer re-open.
        val decision = openLong(timestamp = Clock.System.now() - 1.hours)
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val risk = RecordingRiskManager()
        val trade = closedTrade(
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 30.seconds,
        )
        val exec = FakeTradeExecutor(
            positions = listOf(livePosition(openedAt = Clock.System.now() - 5.minutes)), // newer same-side re-open
            closedTrades = mapOf("BTCUSDT" to listOf(trade)),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes, risk = risk).runCycleSafe()
        assertEquals(1, outcomes.saved.size, "closed-pnl-first records the real outcome despite a newer live position")
        assertEquals(50.0, risk.recorded.single().pnlAbsolute)
    }

    @Test
    fun `zero portfolio equity defers the outcome write`() = runTest {
        // Don't persist portfolioEquityAtClose=0 on a flaky balance read — defer to a later clean cycle.
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 30.seconds,
        )
        val exec = FakeTradeExecutor(balanceUsd = 0.0, closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "must not persist a 0-equity outcome — defer until balance reads cleanly")
        assertTrue(repo.closedIds.isEmpty(), "decision stays open for a later cycle")
    }

    @Test
    fun `failed open-positions read skips the cycle without orphan-closing`() = runTest {
        // A transient position-read failure must NOT be read as "no positions" → never orphan-close on it.
        val oldDecision = openLong(timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val risk = RecordingRiskManager()
        val exec = FakeTradeExecutor(positionsReadFails = true, closedTrades = mapOf("BTCUSDT" to emptyList()))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes, risk = risk).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty())
        assertTrue(repo.closedIds.isEmpty(), "a failed position read must NOT orphan-close a decision")
        assertTrue(risk.recomputeCalls >= 1, "loss fallbacks are still recomputed on a skipped cycle")
    }

    @Test
    fun `failed closed-trades read defers the decision without orphan-closing`() = runTest {
        // A throwing closed-pnl read is "couldn't check", not "no close" — defer rather than fabricate.
        val oldDecision = openLong(timestamp = Clock.System.now() - 7.hours)
        val repo = FakeDecisionRepo(listOf(oldDecision))
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(closedReadFails = true) // no live position, but the closed-pnl read throws
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty())
        assertTrue(repo.closedIds.isEmpty(), "a failed closed-pnl read must NOT orphan-close")
    }

    @Test
    fun `external position with no matching decision is silently ignored`() = runTest {
        val repo = FakeDecisionRepo(emptyList())
        val outcomes = FakeOutcomeRepo()
        val exec = FakeTradeExecutor(
            positions = listOf(livePosition(symbol = "ETHUSDT")),
        )
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty())
    }

    @Test
    fun `rerun is idempotent via findByDecisionId short-circuit`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 2.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        val w = worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes)
        w.runCycleSafe()
        // Decision is now marked closed so findOpen returns empty; a second cycle is a no-op.
        w.runCycleSafe()
        assertEquals(1, outcomes.saved.size)
    }

    @Test
    fun `crash between save and markClosed is recovered on next cycle`() = runTest {
        // Simulate: outcome row already exists (previous cycle saved but crashed before
        // markClosed). Decision remains in findOpen() with is_open=true. Next cycle must
        // run markClosed idempotently rather than short-circuiting forever.
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val preExistingOutcome = DecisionOutcome(
            decisionId = decision.id,
            tradingMode = decision.tradingMode,
            autonomyPhase = decision.autonomyPhase,
            entryPrice = decision.entryPrice,
            exitPrice = 105.0,
            pnlAbsolute = 50.0,
            pnlPercent = 5.0,
            duration = kotlin.time.Duration.ZERO,
            maxDrawdown = 0.0,
            maxProfit = 0.0,
            exitReason = ExitReason.UNKNOWN,
            marketConditions = "",
            closedAt = decision.timestamp + 1.seconds,
            portfolioEquityAtClose = 10_000.0,
        )
        val outcomes = FakeOutcomeRepo(mapOf(decision.id to preExistingOutcome))
        val exec = FakeTradeExecutor(closedTrades = emptyMap())
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes).runCycleSafe()
        // Crash recovery should call markClosed, without writing a duplicate save.
        assertEquals(listOf("d1"), repo.closedIds)
        assertTrue(outcomes.saved.isEmpty())
    }

    @Test
    fun `intra-trade extrema populated from market events`() = runTest {
        val decision = openLong()
        val repo = FakeDecisionRepo(listOf(decision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            avgExitPrice = 105.0,
            createdTime = decision.timestamp + 1.seconds,
            updatedTime = decision.timestamp + 10.minutes,
        )
        val events = listOf(
            priceEvent("BTCUSDT", 102.0, decision.timestamp + 1.minutes),
            priceEvent("BTCUSDT", 96.0, decision.timestamp + 3.minutes),   // worst
            priceEvent("BTCUSDT", 108.0, decision.timestamp + 5.minutes),  // best
            priceEvent("BTCUSDT", 105.0, decision.timestamp + 9.minutes),
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(
            executor = exec,
            decisionRepo = repo,
            outcomeRepo = outcomes,
            eventRepo = FakeMarketEventRepo(events),
        ).runCycleSafe()
        val outcome = outcomes.saved.single()
        // LONG entered at 100; min 96 → maxDrawdown = -4%; max 108 → maxProfit = +8%
        assertEquals(-4.0, outcome.maxDrawdown, 1e-6)
        assertEquals(8.0, outcome.maxProfit, 1e-6)
    }

    @Test
    fun `bootstrap cutoff excludes older decisions`() = runTest {
        val now = Clock.System.now()
        val oldDecision = openLong(id = "old", timestamp = now - 1.hours)
        val newDecision = openLong(id = "new", timestamp = now - 1.minutes)
        val repo = FakeDecisionRepo(listOf(oldDecision, newDecision))
        val outcomes = FakeOutcomeRepo()
        val trade = closedTrade(
            createdTime = now - 30.seconds,
            updatedTime = now - 10.seconds,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("BTCUSDT" to listOf(trade)))
        worker(
            executor = exec,
            decisionRepo = repo,
            outcomeRepo = outcomes,
            config = AppConfig(
                outcomeOrphanHours = 6.0,
                reconcileDecisionsAfter = now - 30.minutes,
            ),
        ).runCycleSafe()
        // Only 'new' reconciles; 'old' is below the cutoff.
        assertEquals(1, outcomes.saved.size)
        assertEquals("new", outcomes.saved.single().decisionId)
    }

    @Test
    fun `re-armed decision does not steal a newer outcome-proven decision's close (C P1 upper bound)`() = runTest {
        // C.P1 / Task #75: an older decision RE-ARMED (is_open=true) for retro-capture, whose OWN close has aged
        // out of Bybit's window, must NOT grab a NEWER same-symbol decision's close. The newer decision is closed
        // WITH an outcome ("outcome-proven"), so it bounds the older's match window from above.
        val now = Clock.System.now()
        val older = openShort(id = "older", symbol = "ETHUSDT", timestamp = now - 10.hours)
        val newer = openShort(id = "newer", symbol = "ETHUSDT", timestamp = now - 2.hours)
        val repo = FakeDecisionRepo(
            openDecisions = listOf(older),           // older is re-armed (open); newer is already closed
            outcomeProvenDecisions = listOf(newer),  // newer is outcome-proven → it bounds older
        )
        val outcomes = FakeOutcomeRepo()
        // Only the NEWER decision's close survives in Bybit's window; older's own close is gone.
        val newerClose = closedTrade(
            symbol = "ETHUSDT", side = SignalDirection.LONG, closedPnlUsd = 99.0,
            createdTime = newer.timestamp + 1.minutes, updatedTime = newer.timestamp + 2.minutes,
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("ETHUSDT" to listOf(newerClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertTrue(outcomes.saved.isEmpty(), "older must NOT capture the newer decision's close (bounded out)")
    }

    @Test
    fun `an outcome-proven next decision bounds the match without shadowing the older's own close`() = runTest {
        // The bound comes from the repo query (open OR outcome-proven), NOT the in-memory open list: the newer
        // decision is already CLOSED (absent from findOpen) yet still bounds. The older decision matches its OWN
        // close and never the newer's.
        val now = Clock.System.now()
        val older = openShort(id = "older", symbol = "ETHUSDT", timestamp = now - 10.hours)
        val newer = openShort(id = "newer", symbol = "ETHUSDT", timestamp = now - 3.hours)
        val repo = FakeDecisionRepo(
            openDecisions = listOf(older),
            outcomeProvenDecisions = listOf(newer),
        )
        val outcomes = FakeOutcomeRepo()
        val olderClose = closedTrade(
            symbol = "ETHUSDT", side = SignalDirection.LONG, orderId = "older-close", closedPnlUsd = 11.0,
            createdTime = older.timestamp + 1.minutes, updatedTime = older.timestamp + 2.minutes, // within [older, newer)
        )
        val newerClose = closedTrade(
            symbol = "ETHUSDT", side = SignalDirection.LONG, orderId = "newer-close", closedPnlUsd = 99.0,
            createdTime = newer.timestamp + 1.minutes, updatedTime = newer.timestamp + 2.minutes, // at/after the bound
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("ETHUSDT" to listOf(olderClose, newerClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertEquals(1, outcomes.saved.size)
        assertEquals(11.0, outcomes.saved.single().pnlAbsolute, "older matches its OWN close, not the newer's")
    }

    @Test
    fun `a phantom no-fill OPEN decision (closed, no outcome) does not bound the match`() = runTest {
        // Codex P1 guard: a decision row is persisted BEFORE execution; a failed/no-fill open is later markClosed
        // but keeps decision_type=OPEN_* with NO outcome. It is NOT "realized" (neither open nor outcome-proven),
        // so it must NOT bound — else it would truncate an older decision's window and drop its valid close.
        val now = Clock.System.now()
        val older = openShort(id = "older", symbol = "ETHUSDT", timestamp = now - 10.hours)
        // The phantom EXISTS in the table (OPEN_* at now-3h) but never filled → closed, no outcome. A buggy
        // any-status bound would pick it (now-3h) and drop older's later close; the realized filter must skip it.
        val phantom = openShort(id = "phantom", symbol = "ETHUSDT", timestamp = now - 3.hours)
        val repo = FakeDecisionRepo(openDecisions = listOf(older), phantomDecisions = listOf(phantom))
        val outcomes = FakeOutcomeRepo()
        val olderClose = closedTrade(
            symbol = "ETHUSDT", side = SignalDirection.LONG, closedPnlUsd = 11.0,
            createdTime = older.timestamp + 1.minutes,
            updatedTime = now - 2.hours, // AFTER the phantom's now-3h — dropped if the phantom wrongly bounded
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("ETHUSDT" to listOf(olderClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertEquals(1, outcomes.saved.size, "the phantom must not bound — older still matches its later close")
        assertEquals(11.0, outcomes.saved.single().pnlAbsolute)
    }

    @Test
    fun `a Close decision between opens does not bound the match (OPEN-type filter)`() = runTest {
        // The bound considers only OPEN_* decisions. A SIGNAL_REVERSAL CloseShort sitting between an open and its
        // closed-pnl must NOT bound (its timestamp would wrongly truncate the window). It is injected into the
        // realized set to prove the OPEN_* type filter excludes it.
        val now = Clock.System.now()
        val older = openShort(id = "older", symbol = "ETHUSDT", timestamp = now - 10.hours)
        val closeBetween = TradingDecision.CloseShort(
            id = "close-between",
            timestamp = now - 6.hours,
            symbol = "ETHUSDT",
            rationale = "reversal",
            consensusScore = 1.0,
            riskScore = 0.0,
            exitPrice = 100.0,
            originalDecisionId = "x",
            positionId = "ETHUSDT_SHORT",
        )
        val repo = FakeDecisionRepo(
            openDecisions = listOf(older),
            outcomeProvenDecisions = listOf(closeBetween), // a CloseShort — must be ignored by the OPEN_* filter
        )
        val outcomes = FakeOutcomeRepo()
        val olderClose = closedTrade(
            symbol = "ETHUSDT", side = SignalDirection.LONG, closedPnlUsd = 11.0,
            createdTime = older.timestamp + 1.minutes,
            updatedTime = now - 2.hours, // AFTER the CloseShort's now-6h — dropped if the CloseShort wrongly bounded
        )
        val exec = FakeTradeExecutor(closedTrades = mapOf("ETHUSDT" to listOf(olderClose)))
        worker(executor = exec, decisionRepo = repo, outcomeRepo = outcomes,
               config = AppConfig(outcomeOrphanHours = 6.0)).runCycleSafe()
        assertEquals(1, outcomes.saved.size, "a CloseShort must not bound — older still matches its later close")
        assertEquals(11.0, outcomes.saved.single().pnlAbsolute)
    }

    private fun priceEvent(symbol: String, price: Double, timestamp: Instant) =
        MarketEvent.PriceUpdate(
            id = "px-$timestamp",
            timestamp = timestamp,
            source = DataSource.BYBIT,
            symbol = symbol,
            price = price,
            volume24h = 0.0,
            changePercent24h = 0.0,
        )
}
