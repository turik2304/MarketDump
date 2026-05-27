package com.marketdump.strategy

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.ExitReason
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.MarketRegime
import com.marketdump.core.model.OperatingPhase
import com.marketdump.core.model.TradingMode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class RiskManagerImplOutcomeTest {

    private class StubOutcomeRepo(initial: List<DecisionOutcome> = emptyList()) : DecisionOutcomeRepository {
        val rows = initial.toMutableList()
        override suspend fun save(outcome: DecisionOutcome) {
            rows.add(outcome)
        }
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

    private fun riskManager(
        outcomeRepo: DecisionOutcomeRepository,
        config: AppConfig = AppConfig(
            maxDailyLossPercent = 3.0,
            maxWeeklyLossPercent = 7.0,
        ),
    ): Pair<RiskManagerImpl, FallbackStateRegistry> {
        val registry = FallbackStateRegistry(InMemoryFallbackStateRepository)
        val impl = RiskManagerImpl(
            config = config,
            positionSizer = PositionSizer(config),
            fallbackRegistry = registry,
            assetEligibility = AssetEligibilityService(StaticTradingUniverse),
            outcomeRepo = outcomeRepo,
        )
        return impl to registry
    }

    private fun outcome(
        id: String,
        pnlAbsolute: Double,
        portfolioEquityAtClose: Double = 10_000.0,
        closedAt: Instant = Clock.System.now(),
    ) = DecisionOutcome(
        decisionId = id,
        tradingMode = TradingMode.PAPER,
        autonomyPhase = OperatingPhase.PAPER_SUPPORT,
        entryPrice = 100.0,
        exitPrice = 100.0,
        pnlAbsolute = pnlAbsolute,
        pnlPercent = pnlAbsolute / 1000.0 * 100,  // notional=1000 for a 10-share position @ 100
        duration = Duration.ZERO,
        maxDrawdown = 0.0,
        maxProfit = 0.0,
        exitReason = ExitReason.UNKNOWN,
        marketConditions = "",
        closedAt = closedAt,
        portfolioEquityAtClose = portfolioEquityAtClose,
        currentRegime = MarketRegime.UNKNOWN,
    )

    @Test
    fun `single small loss below daily threshold does not activate`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        val loss = outcome("d1", pnlAbsolute = -100.0)  // -1% of portfolio
        repo.save(loss)
        rm.recordOutcome(loss)
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
    }

    @Test
    fun `cumulative daily loss above threshold activates DAILY_LOSS_EXCEEDED`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        val l1 = outcome("d1", pnlAbsolute = -200.0)  // -2%
        val l2 = outcome("d2", pnlAbsolute = -200.0)  // -2%, cumulative -4% > 3%
        repo.save(l1)
        repo.save(l2)
        rm.recordOutcome(l2)
        val states = registry.activeStates()
        assertTrue(states.any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
        assertTrue(states.any { it.mode == FallbackMode.TRADING_HALTED })
    }

    @Test
    fun `recovery outcome deactivates DAILY_LOSS_EXCEEDED`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        // Initial loss triggers daily
        val l1 = outcome("d1", pnlAbsolute = -350.0)  // -3.5%
        repo.save(l1)
        rm.recordOutcome(l1)
        assertTrue(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
        // Big win brings daily above threshold
        val w1 = outcome("d2", pnlAbsolute = 200.0)  // +2%, sum -1.5% > -3%
        repo.save(w1)
        rm.recordOutcome(w1)
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
    }

    @Test
    fun `weekly threshold fires independently from daily`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        // Spread losses across 7 days so daily stays within bounds but weekly exceeds
        val now = Clock.System.now()
        repo.save(outcome("d1", pnlAbsolute = -250.0, closedAt = now - 26.hours))  // outside 24h
        repo.save(outcome("d2", pnlAbsolute = -250.0, closedAt = now - 48.hours))
        repo.save(outcome("d3", pnlAbsolute = -300.0, closedAt = now - 72.hours))
        // Sum over 7d = -8%, over 24h = 0%
        val trigger = outcome("d4", pnlAbsolute = -10.0, closedAt = now)
        repo.save(trigger)
        rm.recordOutcome(trigger)
        val states = registry.activeStates()
        assertTrue(states.any { it.trigger == FallbackTrigger.WEEKLY_LOSS_EXCEEDED })
        assertFalse(states.any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
    }

    @Test
    fun `outcome older than 7 days is excluded from rolling window`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        val now = Clock.System.now()
        // Very old big loss shouldn't count
        repo.save(outcome("old", pnlAbsolute = -2000.0, closedAt = now - 8.days))
        val small = outcome("d1", pnlAbsolute = -50.0, closedAt = now)
        repo.save(small)
        rm.recordOutcome(small)
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.WEEKLY_LOSS_EXCEEDED })
    }

    @Test
    fun `big trade-return percent on tiny position does not trigger portfolio halt`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        // 100% trade-return loss on a $10 notional: portfolio hit = $10 / $10k = 0.1%
        val outcome = outcome("d1", pnlAbsolute = -10.0, portfolioEquityAtClose = 10_000.0)
        repo.save(outcome)
        rm.recordOutcome(outcome)
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
    }

    @Test
    fun `recomputeLossFallbacks clears stale halt even without new outcome`() = runTest {
        val repo = StubOutcomeRepo()
        val (rm, registry) = riskManager(repo)
        // Trigger DAILY halt via a loss, then age the row past the 24h window.
        val now = Clock.System.now()
        repo.save(outcome("old", pnlAbsolute = -350.0, closedAt = now - 23.hours))
        rm.recomputeLossFallbacks()
        assertTrue(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })

        // Simulate 2 hours later — the only loss is now 25h old and should be excluded.
        repo.rows.clear()
        repo.save(outcome("old", pnlAbsolute = -350.0, closedAt = now - 25.hours))
        rm.recomputeLossFallbacks()
        assertFalse(registry.activeStates().any { it.trigger == FallbackTrigger.DAILY_LOSS_EXCEEDED })
    }
}
