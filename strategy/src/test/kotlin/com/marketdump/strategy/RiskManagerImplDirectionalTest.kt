package com.marketdump.strategy

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.TradeAction
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class RiskManagerImplDirectionalTest {

    private val emptyOutcomeRepo = object : DecisionOutcomeRepository {
        override suspend fun save(outcome: DecisionOutcome) = Unit
        override suspend fun findByDecisionId(decisionId: String): DecisionOutcome? = null
        override suspend fun findSince(since: Instant): List<DecisionOutcome> = emptyList()
        override suspend fun findEligibleForCalibration(
            windowStart: Instant,
            windowEnd: Instant,
            cutoff: Instant?,
        ): List<DecisionOutcome> = emptyList()
    }

    private fun buildManager(): RiskManagerImpl {
        val config = AppConfig()
        return RiskManagerImpl(
            config,
            PositionSizer(config),
            FallbackStateRegistry(InMemoryFallbackStateRepository),
            AssetEligibilityService(StaticTradingUniverse),
            emptyOutcomeRepo,
        )
    }

    @Test
    fun `no fallback — both OPEN and CLOSE allowed`() = runTest {
        val mgr = buildManager()
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `TRADING_HALTED — blocks OPEN, allows CLOSE`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.DAILY_LOSS_EXCEEDED)
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `RISK_ONLY (AI providers unavailable) — blocks both`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `ALERT_ONLY (exchange incident) — blocks both`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.EXCHANGE_INCIDENT)
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `FROZEN_POLICY — blocks OPEN, allows CLOSE`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.INSUFFICIENT_OUTCOMES)
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `DEGRADED_DATA — allows both (threshold raised elsewhere)`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.DATA_SOURCE_UNAVAILABLE)
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `LIVE_UNDERPERFORMS_PAPER trigger — blocks OPEN, allows CLOSE (maps to TRADING_HALTED)`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.LIVE_UNDERPERFORMS_PAPER)
        assertFalse(mgr.isTradingAllowed("BTCUSDT", TradeAction.OPEN))
        assertTrue(mgr.isTradingAllowed("BTCUSDT", TradeAction.CLOSE))
    }

    @Test
    fun `default action parameter keeps existing OPEN behavior`() = runTest {
        val mgr = buildManager()
        mgr.activateFallback(FallbackTrigger.DAILY_LOSS_EXCEEDED)
        // Calling without explicit action should behave as OPEN per interface default.
        assertFalse(mgr.isTradingAllowed("BTCUSDT"))
    }
}
