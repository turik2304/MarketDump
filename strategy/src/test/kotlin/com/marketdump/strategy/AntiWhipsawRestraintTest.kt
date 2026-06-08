package com.marketdump.strategy

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.TradingDecision
import com.marketdump.core.model.TradingMode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class AntiWhipsawRestraintTest {

    private val btc = "BTCUSDT"
    private val eth = "ETHUSDT"

    private data class StopSpec(
        val decisionId: String,
        val symbol: String,
        val closedAt: Instant,
        val exitReason: ExitReason = ExitReason.STOP_LOSS,
        val tradingMode: TradingMode = TradingMode.PAPER,
        /** false → DecisionRepository.findById returns null (the non-fatal symbol-resolution skip path). */
        val resolvable: Boolean = true,
    )

    private class StubOutcomeRepo(initial: List<DecisionOutcome>) : DecisionOutcomeRepository {
        val rows = initial.toMutableList()
        override suspend fun save(outcome: DecisionOutcome) { rows.add(outcome) }
        override suspend fun findByDecisionId(decisionId: String): DecisionOutcome? =
            rows.firstOrNull { it.decisionId == decisionId }
        override suspend fun findSince(since: Instant): List<DecisionOutcome> =
            rows.filter { it.closedAt >= since }
        override suspend fun findEligibleForCalibration(
            windowStart: Instant,
            windowEnd: Instant,
            cutoff: Instant?,
        ): List<DecisionOutcome> = emptyList()
    }

    /** decisionId → symbol; an id absent from the map makes findById return null (skip path). */
    private class StubDecisionRepo(val symbolById: MutableMap<String, String>) : DecisionRepository {
        override suspend fun save(decision: TradingDecision) {}
        override suspend fun findById(id: String): TradingDecision? {
            val symbol = symbolById[id] ?: return null
            return TradingDecision.OpenLong(
                id = id,
                timestamp = Clock.System.now(),
                symbol = symbol,
                rationale = "",
                consensusScore = 1.0,
                riskScore = 0.0,
                entryPrice = 100.0,
                targetPrice = 103.0,
                stopLossPrice = 80.0,
                positionSizePercent = 5.0,
                timeHorizon = TimeHorizon.SHORT,
            )
        }
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) {}
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: Instant): Instant? = null
    }

    private fun config(
        enabled: Boolean = true,
        cycleMinutes: Long = 120,
        threshold: Int = 3,
        lookbackCycles: Int = 4,
        cooldownCycles: Int = 2,
        tradingMode: TradingMode = TradingMode.PAPER,
    ) = AppConfig(
        tradingMode = tradingMode,
        antiWhipsawEnabled = enabled,
        analysisCycleIntervalMinutes = cycleMinutes,
        antiWhipsawStopCountThreshold = threshold,
        antiWhipsawLookbackCycles = lookbackCycles,
        antiWhipsawCooldownCycles = cooldownCycles,
    )

    private fun outcomeOf(spec: StopSpec) = DecisionOutcome(
        decisionId = spec.decisionId,
        tradingMode = spec.tradingMode,
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
        entryPrice = 100.0,
        exitPrice = 95.0,
        pnlAbsolute = -50.0,
        pnlPercent = -5.0,
        duration = Duration.ZERO,
        maxDrawdown = 0.0,
        maxProfit = 0.0,
        exitReason = spec.exitReason,
        marketConditions = "",
        closedAt = spec.closedAt,
        portfolioEquityAtClose = 10_000.0,
    )

    private inner class Harness(
        val restraint: AntiWhipsawRestraint,
        val registry: FallbackStateRegistry,
        val riskManager: RiskManagerImpl,
        val outcomeRepo: StubOutcomeRepo,
        val decisionRepo: StubDecisionRepo,
    ) {
        /** Persist a stop (mirrors OutcomeReconciliationWorker saving the outcome before recordOutcome). */
        fun persist(spec: StopSpec) {
            outcomeRepo.rows.add(outcomeOf(spec))
            if (spec.resolvable) decisionRepo.symbolById[spec.decisionId] = spec.symbol
        }
    }

    private fun build(stops: List<StopSpec>, config: AppConfig = config()): Harness {
        val outcomeRepo = StubOutcomeRepo(stops.map { outcomeOf(it) })
        val symbolById = stops.filter { it.resolvable }.associate { it.decisionId to it.symbol }.toMutableMap()
        val decisionRepo = StubDecisionRepo(symbolById)
        val registry = FallbackStateRegistry(InMemoryFallbackStateRepository)
        val restraint = AntiWhipsawRestraint(config, outcomeRepo, decisionRepo, registry)
        val rm = RiskManagerImpl(
            config = config,
            positionSizer = PositionSizer(config),
            fallbackRegistry = registry,
            assetEligibility = AssetEligibilityService(StaticTradingUniverse),
            outcomeRepo = outcomeRepo,
            antiWhipsaw = restraint,
        )
        return Harness(restraint, registry, rm, outcomeRepo, decisionRepo)
    }

    private suspend fun lossClusteringActive(registry: FallbackStateRegistry): Boolean =
        registry.activeStates().any { it.trigger == FallbackTrigger.LOSS_CLUSTERING }

    // --- Per-symbol cooldown -------------------------------------------------

    @Test
    fun `disabled is a complete no-op`() = runTest {
        val now = Clock.System.now()
        val h = build(
            stops = listOf(
                StopSpec("d1", btc, now - 5.minutes),
                StopSpec("d2", btc, now - 10.minutes),
                StopSpec("d3", btc, now - 15.minutes),
            ),
            config = config(enabled = false),
        )
        assertFalse(h.restraint.symbolCooldownActive(btc))
        h.restraint.recompute()
        assertFalse(lossClusteringActive(h.registry))
    }

    @Test
    fun `recent STOP_LOSS blocks that symbol but not another`() = runTest {
        val now = Clock.System.now()
        val h = build(listOf(StopSpec("d1", btc, now - 10.minutes)))
        assertTrue(h.restraint.symbolCooldownActive(btc), "BTC just stopped → cooldown active")
        assertFalse(h.restraint.symbolCooldownActive(eth), "ETH never stopped → no cooldown")
    }

    @Test
    fun `symbol cooldown expires at closedAt plus cooldown`() = runTest {
        val now = Clock.System.now()
        // cooldown = 2 cycles * 120m = 240m; a stop 241m ago is past the window.
        val h = build(listOf(StopSpec("d1", btc, now - 241.minutes)))
        assertFalse(h.restraint.symbolCooldownActive(btc))
    }

    @Test
    fun `TAKE_PROFIT close does not start a cooldown`() = runTest {
        val now = Clock.System.now()
        val h = build(listOf(StopSpec("d1", btc, now - 10.minutes, exitReason = ExitReason.TAKE_PROFIT)))
        assertFalse(h.restraint.symbolCooldownActive(btc))
    }

    @Test
    fun `unresolvable decision is skipped (non-fatal), does not block`() = runTest {
        val now = Clock.System.now()
        // findById returns null for this outcome → resolveSymbol skips it rather than crashing.
        val h = build(listOf(StopSpec("d1", btc, now - 10.minutes, resolvable = false)))
        assertFalse(h.restraint.symbolCooldownActive(btc))
    }

    @Test
    fun `LIVE-mode stop is ignored by a PAPER config (tradingMode filter)`() = runTest {
        val now = Clock.System.now()
        val h = build(
            stops = listOf(StopSpec("d1", btc, now - 10.minutes, tradingMode = TradingMode.LIVE)),
            config = config(tradingMode = TradingMode.PAPER),
        )
        assertFalse(h.restraint.symbolCooldownActive(btc))
    }

    // --- Global loss-clustering breaker -------------------------------------

    @Test
    fun `cluster at threshold arms the global breaker, halting OPENs while allowing CLOSEs`() = runTest {
        val now = Clock.System.now()
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
                StopSpec("d3", btc, now - 30.minutes),
            ),
        )
        h.restraint.recompute()
        assertTrue(lossClusteringActive(h.registry))
        assertTrue(h.registry.isTradingHalted())
        assertFalse(h.riskManager.isTradingAllowed(btc, TradeAction.OPEN), "OPENs halted")
        assertTrue(h.riskManager.isTradingAllowed(btc, TradeAction.CLOSE), "CLOSEs still allowed")
    }

    @Test
    fun `below threshold does not arm the breaker`() = runTest {
        val now = Clock.System.now()
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
            ),
        )
        h.restraint.recompute()
        assertFalse(lossClusteringActive(h.registry))
    }

    @Test
    fun `onOutcome arms once the completing stop lands, but TAKE_PROFIT does not`() = runTest {
        val now = Clock.System.now()
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
            ),
        )
        // A take-profit close must not arm the breaker even with two prior stops present.
        h.restraint.onOutcome(outcomeOf(StopSpec("tp", btc, now, exitReason = ExitReason.TAKE_PROFIT)))
        assertFalse(lossClusteringActive(h.registry))
        // The third STOP_LOSS completes the cluster → armed.
        val third = StopSpec("d3", btc, now)
        h.persist(third)
        h.restraint.onOutcome(outcomeOf(third))
        assertTrue(lossClusteringActive(h.registry))
    }

    @Test
    fun `expired cluster does not re-trip even when all stops are within lookback`() = runTest {
        val now = Clock.System.now()
        // lookback = 4*120 = 480m, cooldown = 2*120 = 240m. Latest stop 300m ago: inside lookback but
        // past cooldown ⇒ closedAt+cooldown = now-60m < now ⇒ must NOT arm.
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 300.minutes),
                StopSpec("d2", eth, now - 320.minutes),
                StopSpec("d3", btc, now - 340.minutes),
            ),
        )
        h.restraint.recompute()
        assertFalse(lossClusteringActive(h.registry))
    }

    @Test
    fun `recompute reconstructs an active cluster after a restart`() = runTest {
        val now = Clock.System.now()
        // Fresh registry (no in-memory state) + recompute() == the boot recovery path.
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
                StopSpec("d3", btc, now - 30.minutes),
            ),
        )
        h.restraint.recompute()
        assertTrue(lossClusteringActive(h.registry))
    }

    @Test
    fun `re-arm is idempotent (same anchored expiry, single state)`() = runTest {
        val now = Clock.System.now()
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
                StopSpec("d3", btc, now - 30.minutes),
            ),
        )
        h.restraint.recompute()
        val first = h.registry.activeStates().filter { it.trigger == FallbackTrigger.LOSS_CLUSTERING }
        h.restraint.recompute()
        val second = h.registry.activeStates().filter { it.trigger == FallbackTrigger.LOSS_CLUSTERING }
        assertEquals(1, first.size)
        assertEquals(1, second.size)
        assertEquals(first.single().expiresAt, second.single().expiresAt, "expiry must not drift on re-evaluate")
    }

    @Test
    fun `disabling the flag clears a durable LOSS_CLUSTERING halt (instant revert)`() = runTest {
        val now = Clock.System.now()
        val h = build(
            listOf(
                StopSpec("d1", btc, now - 10.minutes),
                StopSpec("d2", eth, now - 20.minutes),
                StopSpec("d3", btc, now - 30.minutes),
            ),
        )
        h.restraint.recompute()
        assertTrue(lossClusteringActive(h.registry), "armed while enabled")

        // Redeploy with the flag OFF, sharing the durable registry/repos (== restart with the halt restored).
        val off = AntiWhipsawRestraint(config(enabled = false), h.outcomeRepo, h.decisionRepo, h.registry)
        off.recompute()
        assertFalse(lossClusteringActive(h.registry), "disabling must clear the durable halt (instant revert)")
    }

    @Test
    fun `recompute restores an earlier still-cooling cluster despite a later isolated stop`() = runTest {
        val now = Clock.System.now()
        // cycle 30m, lookback 2 (60m), cooldown 6 (180m). Cluster of 3 within 60m, tail 100m ago →
        // expiry = -100m + 180m = +80m (still active). A lone stop 10m ago sits outside the cluster's
        // 60m window, so a single-latest-stop scan would miss the still-cooling earlier cluster.
        val cfg = config(cycleMinutes = 30, threshold = 3, lookbackCycles = 2, cooldownCycles = 6)
        val h = build(
            listOf(
                StopSpec("c1", btc, now - 140.minutes),
                StopSpec("c2", eth, now - 120.minutes),
                StopSpec("c3", btc, now - 100.minutes),
                StopSpec("isolated", eth, now - 10.minutes),
            ),
            config = cfg,
        )
        h.restraint.recompute()
        assertTrue(lossClusteringActive(h.registry), "earlier still-cooling cluster must be restored on recompute")
    }

    // --- assess() integration ------------------------------------------------

    @Test
    fun `assess blocks an OPEN on a symbol in anti-whipsaw cooldown`() = runTest {
        val now = Clock.System.now()
        val h = build(listOf(StopSpec("d1", btc, now - 10.minutes)))
        val blocked = h.riskManager.assess(proposed(btc), balance(), emptyList())
        assertTrue(blocked.blockingRules.any { it.contains("anti-whipsaw", ignoreCase = true) })
        // A symbol with no recent stop is not anti-whipsaw-blocked.
        val ok = h.riskManager.assess(proposed(eth), balance(), emptyList())
        assertFalse(ok.blockingRules.any { it.contains("anti-whipsaw", ignoreCase = true) })
    }

    @Test
    fun `assess adds no anti-whipsaw block when disabled`() = runTest {
        val now = Clock.System.now()
        val h = build(listOf(StopSpec("d1", btc, now - 10.minutes)), config = config(enabled = false))
        val r = h.riskManager.assess(proposed(btc), balance(), emptyList())
        assertFalse(r.blockingRules.any { it.contains("anti-whipsaw", ignoreCase = true) })
    }

    private fun proposed(symbol: String) = ProposedDecision(
        symbol = symbol,
        direction = SignalDirection.LONG,
        rationale = "",
        entryPrice = 100.0,
        stopLossPrice = 80.0,
        targetPrice = 103.0,
        requestedPositionSizePercent = 5.0,
        timeHorizon = TimeHorizon.SHORT,
    )

    private fun balance() = PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 10_000.0)
}
