package com.marketdump.app.backtest.decision

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReplayBootstrapTest {

    private fun scored(pnl: Double, r: Double, action: ReplayAction, day: Long) =
        ReplayMetrics.ScoredCase(
            case = ReplayCase(
                decisionId = "d", cycleId = "c", symbol = "BTCUSDT", direction = "LONG",
                entryTimeMs = 0, entryPrice = 100.0, stopLossPrice = 99.0, targetPrice = 103.0,
                positionSizePercent = 5.0, consensusScore = 1.0, riskScore = 0.0, providers = emptyList(),
                outcome = ReplayOutcome(exitReason = "X", pnlPercent = pnl),
            ),
            action = action,
            realizedR = r,
            features = ReplayFeatureSet(emptyMap()),
            utcDay = day,
        )

    @Test
    fun `bootstrap is deterministic for a fixed seed`() {
        val cases = (0 until 12).map { scored(-2.0, -2.0, ReplayAction.Veto("x"), it.toLong()) }
        assertEquals(ReplayMetrics.pairedBootstrap(cases).lowerBound, ReplayMetrics.pairedBootstrap(cases).lowerBound)
    }

    @Test
    fun `all-kept yields zero delta and zero lower bound`() {
        val cases = (0 until 12).map { scored(1.5, 1.5, ReplayAction.TakeRecorded, it.toLong()) }
        val ci = ReplayMetrics.pairedBootstrap(cases)
        assertEquals(0.0, ci.meanDelta, 1e-9)
        assertEquals(0.0, ci.lowerBound, 1e-9)
    }

    @Test
    fun `vetoing losers across many UTC days gives a positive lower bound`() {
        // Each of 12 days: one kept winner (deltaR = 0) + one vetoed loser (deltaR = -(-2) = +2).
        val cases = (0 until 12).flatMap { d ->
            listOf(
                scored(2.0, 2.0, ReplayAction.TakeRecorded, d.toLong()),
                scored(-2.0, -2.0, ReplayAction.Veto("loser"), d.toLong()),
            )
        }
        val ci = ReplayMetrics.pairedBootstrap(cases)
        assertTrue(ci.meanDelta > 0.0)
        assertTrue(ci.lowerBound > 0.0, "expected positive lower bound, got ${ci.lowerBound}")
    }
}
