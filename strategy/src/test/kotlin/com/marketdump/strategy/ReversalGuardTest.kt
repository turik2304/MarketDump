package com.marketdump.strategy

import com.marketdump.core.api.DecisionRepository
import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.Position
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TradingDecision
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * Behavior-characterization for ReversalGuard across the v2 contract change: the guard now
 * consumes a source-neutral [DirectionResolution.Directional] whose [reversalEligible] carries
 * the source's own reversal bar (committee: avgConfidence >= reversalConfidenceThreshold).
 * Every scenario + outcome below is IDENTICAL to the pre-v2 suite — only construction changed.
 */
class ReversalGuardTest {

    private val fakeDecisionRepo = object : DecisionRepository {
        override suspend fun save(decision: TradingDecision) = Unit
        override suspend fun findById(id: String): TradingDecision? = null
        override suspend fun findOpen(limit: Int): List<TradingDecision> = emptyList()
        override suspend fun findLatestOpenBySymbol(symbol: String): TradingDecision? = null
        override suspend fun markClosed(decisionId: String) = Unit
        override suspend fun findLatestCloseForOriginalDecision(originalDecisionId: String): TradingDecision? = null
        override suspend fun findNextPositionOpenTimestampAfter(symbol: String, after: kotlin.time.Instant): kotlin.time.Instant? = null
    }

    private fun guardWith(
        reversalEnabled: Boolean = true,
        reversalShadowMode: Boolean = false,
        reversalConfidenceThreshold: Double = 0.75,
        reversalConfirmationCycles: Int = 1,
    ) = ReversalGuard(
        AppConfig(
            reversalEnabled = reversalEnabled,
            reversalShadowMode = reversalShadowMode,
            reversalConfidenceThreshold = reversalConfidenceThreshold,
            reversalConfirmationCycles = reversalConfirmationCycles,
        ),
        fakeDecisionRepo,
    )

    private fun position(side: SignalDirection, symbol: String = "BTCUSDT") = Position(
        symbol = symbol,
        side = side,
        size = 0.1,
        entryPrice = 100.0,
        markPrice = 100.0,
        positionId = "${symbol}_$side",
    )

    /**
     * Committee-shaped resolution: [score] plays the legacy avgConfidence role and
     * [reversalEligible] mirrors the source's own `score >= threshold` computation
     * (which lives in CommitteeDirectionSource, exercised by the engine-level suites).
     */
    private fun directional(
        direction: SignalDirection,
        score: Double = 0.80,
        reversalEligible: Boolean = true,
        consensusRatio: Double = 1.0,
        ruleIds: List<String> = emptyList(),
    ) = DirectionResolution.Directional(
        source = DirectionSourceKind.COMMITTEE,
        direction = direction,
        score = score,
        consensusRatio = consensusRatio,
        reversalEligible = reversalEligible,
        rationale = "test",
        ruleIds = ruleIds,
        timeHorizon = TimeHorizon.MEDIUM,
    )

    private fun skipOrFail(outcome: ReversalGuard.Outcome): ReversalGuard.Outcome.Skip = when (outcome) {
        is ReversalGuard.Outcome.Skip -> outcome
        is ReversalGuard.Outcome.Close -> fail("expected Skip, got Close: ${outcome.decision}")
    }

    private fun closeOrFail(outcome: ReversalGuard.Outcome): ReversalGuard.Outcome.Close = when (outcome) {
        is ReversalGuard.Outcome.Close -> outcome
        is ReversalGuard.Outcome.Skip -> fail("expected Close, got Skip(${outcome.reason})")
    }

    @Test
    fun `disabled returns reversal_disabled`() = runTest {
        val outcome = guardWith(reversalEnabled = false).evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.SHORT),
            recordedPrice = 100.0,
        )
        assertEquals("reversal_disabled", skipOrFail(outcome).reason)
    }

    @Test
    fun `same direction consensus skips`() = runTest {
        val outcome = guardWith().evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.LONG),
            recordedPrice = 100.0,
        )
        assertEquals("same_direction", skipOrFail(outcome).reason)
    }

    @Test
    fun `neutral resolution skips (not opposing) — defensive, engine never emits it`() = runTest {
        val outcome = guardWith().evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.NEUTRAL),
            recordedPrice = 100.0,
        )
        assertEquals("same_direction", skipOrFail(outcome).reason)
    }

    @Test
    fun `below the source reversal bar skips with the stable legacy reason`() = runTest {
        // Legacy scenario: avgConfidence 0.70 < threshold 0.75 ⇒ the source resolves
        // reversalEligible=false; the guard's outcome + reason string are unchanged.
        val outcome = guardWith(reversalConfidenceThreshold = 0.75).evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.SHORT, score = 0.70, reversalEligible = false),
            recordedPrice = 100.0,
        )
        assertEquals("below_confidence_threshold", skipOrFail(outcome).reason)
    }

    @Test
    fun `shadow mode yields shadow_close skip`() = runTest {
        val outcome = guardWith(reversalShadowMode = true).evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.SHORT),
            recordedPrice = 100.0,
        )
        assertTrue(skipOrFail(outcome).reason.startsWith("shadow_close:"))
    }

    @Test
    fun `reversal close LONG emits CloseLong`() = runTest {
        val outcome = guardWith().evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.SHORT, ruleIds = listOf("WHALE_ACCUMULATION")),
            recordedPrice = 101.5,
        )
        val decision = closeOrFail(outcome).decision
        assertTrue(decision is TradingDecision.CloseLong, "expected CloseLong, got ${decision::class.simpleName}")
        decision as TradingDecision.CloseLong
        assertEquals("BTCUSDT", decision.symbol)
        assertEquals(101.5, decision.exitPrice)
        assertEquals("BTCUSDT_LONG", decision.positionId)
        assertEquals("", decision.originalDecisionId) // fake repo returns null
        assertEquals(1.0, decision.consensusScore)
        assertEquals(0.0, decision.riskScore)
        assertEquals(listOf("WHALE_ACCUMULATION"), decision.triggeringSignalIds)
    }

    @Test
    fun `reversal close SHORT emits CloseShort`() = runTest {
        val outcome = guardWith().evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.SHORT),
            resolution = directional(SignalDirection.LONG, ruleIds = listOf("CAPITULATION_BOTTOM")),
            recordedPrice = 99.0,
        )
        val decision = closeOrFail(outcome).decision
        assertTrue(decision is TradingDecision.CloseShort, "expected CloseShort, got ${decision::class.simpleName}")
        decision as TradingDecision.CloseShort
        assertEquals(99.0, decision.exitPrice)
    }

    @Test
    fun `confirmation cycles greater than 1 is coerced to 1 and still emits Close`() = runTest {
        val outcome = guardWith(reversalConfirmationCycles = 3).evaluate(
            symbol = "BTCUSDT",
            existingPosition = position(SignalDirection.LONG),
            resolution = directional(SignalDirection.SHORT),
            recordedPrice = 100.0,
        )
        // Should behave as N=1: emit Close on current-cycle consensus alone.
        closeOrFail(outcome)
    }
}
