package com.marketdump.app.backtest.decision

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DecisionReplayFixtureTest {

    private fun load(name: String): String =
        this::class.java.getResourceAsStream(name)!!.bufferedReader().readText()

    @Test
    fun `parses the synthetic fixture`() {
        val fx = ReplayFixture.parse(load("/replay/synthetic-fixture.json"))
        assertEquals(1, fx.schemaVersion)
        assertEquals(2, fx.cases.size)
        val long = fx.cases.first { it.decisionId == "dec-long-1" }
        assertEquals("LONG", long.direction)
        assertEquals(100.0, long.entryPrice)
        assertEquals(2, long.providers.size)
        assertEquals("TAKE_PROFIT", long.outcome.exitReason)
        assertEquals(2.5, long.outcome.pnlPercent)
        assertEquals(1780758000000L, long.outcome.exitTimeMs)
        assertEquals(1780758060000L, long.outcome.outcomeCreatedAtMs)
        assertEquals("SHORT", fx.cases.first { it.decisionId == "dec-short-1" }.direction)
    }

    @Test
    fun `ignores unknown keys so a future exporter superset does not break parsing`() {
        val json = """
            {"schema_version":1,"cases":[
              {"decision_id":"d","cycle_id":"c","symbol":"BTCUSDT","direction":"LONG",
               "entry_time_ms":1,"entry_price":100.0,"stop_loss_price":99.0,"target_price":103.0,
               "position_size_percent":5.0,"consensus_score":1.0,"risk_score":0.0,"providers":[],
               "future_unknown_column":"ignored",
               "outcome":{"exit_reason":"TAKE_PROFIT","pnl_percent":1.0,"some_new_field":42}}
            ]}
        """.trimIndent()
        val fx = ReplayFixture.parse(json)
        assertEquals(1, fx.cases.size)
        assertTrue(fx.cases[0].providers.isEmpty())
        assertEquals(1.0, fx.cases[0].outcome.pnlPercent)
        // A legacy fixture without the knowledge-time fields reads as null (the memory policy then refuses).
        assertNull(fx.cases[0].outcome.exitTimeMs)
        assertNull(fx.cases[0].outcome.outcomeCreatedAtMs)
    }

    @Test
    fun `parses schema v3 candidate_points with raw per-provider signals`() {
        val json = """
            {"schema_version":3,"cases":[],"candidate_points":[
              {"cycle_id":"cyc-1","symbol":"BTCUSDT","decision_ts_ms":1700000000000,"has_taken":true,
               "providers":[
                 {"provider":"anthropic","model_id":"claude","signals":[{"direction":"LONG","confidence":0.8}]},
                 {"provider":"openai","model_id":"gpt","signals":[{"direction":"LONG","confidence":0.7},{"direction":"NEUTRAL","confidence":0.4}]}
               ]}
            ]}
        """.trimIndent()
        val fx = ReplayFixture.parse(json)
        assertEquals(3, fx.schemaVersion)
        assertEquals(1, fx.candidatePoints.size)
        val cp = fx.candidatePoints[0]
        assertEquals("cyc-1", cp.cycleId)
        assertEquals("cyc-1:BTCUSDT", cp.pointId)
        assertEquals(1700000000000L, cp.decisionTsMs)
        assertTrue(cp.hasTaken)
        assertEquals(2, cp.providers.size)
        assertEquals(2, cp.providers.first { it.provider == "openai" }.signals.size)
        assertEquals("LONG", cp.providers.first().signals.first().direction)
        assertEquals(0.8, cp.providers.first().signals.first().confidence)
    }

    @Test
    fun `legacy fixture parses with an empty candidate_points section (back-compat)`() {
        val fx = ReplayFixture.parse(load("/replay/synthetic-fixture.json"))
        assertTrue(fx.candidatePoints.isEmpty())
    }
}
