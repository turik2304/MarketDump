package com.marketdump.app.backtest.decision

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `legacy fixtures parse with an empty direction_evaluations section (v1-v3 back-compat)`() {
        val fx = ReplayFixture.parse(load("/replay/synthetic-fixture.json"))
        assertTrue(fx.directionEvaluations.isEmpty())
        assertNull(fx.directionEvaluationsTotal)
    }

    @Test
    fun `parses schema v4 direction_evaluations rows in both lanes`() {
        val json = """
            {"schema_version":4,"cases":[],"direction_evaluations_total":2,"direction_evaluations":[
              {"id":"ev-1","cycle_id":"cyc-1","symbol":"BTCUSDT","evaluated_at_ms":1783938168000,
               "direction_source":"TREND","execution_mode":"MARKET","resolved_direction":"LONG",
               "considered_direction":null,"score":0.23784,"signal_price":64137.3,
               "signal_price_observed_at_ms":1783938168000,"variant":"FOUR_HOUR","reason":null,
               "evidence":{"slope4hPct":0.237841306132755,"slopeFloorPct":0.0},
               "feature_as_of_ms":1783938168000,"dark":true},
              {"id":"ev-2","cycle_id":"cyc-1","symbol":"BTCUSDT","evaluated_at_ms":1783938203000,
               "direction_source":"COMMITTEE","execution_mode":"MARKET","resolved_direction":null,
               "considered_direction":null,"score":0.60333,"signal_price":64137.3,
               "signal_price_observed_at_ms":null,"variant":null,
               "reason":"Consensus 33% below minimum 67%","evidence":{},
               "feature_as_of_ms":null,"dark":false}
            ]}
        """.trimIndent()
        val fx = ReplayFixture.parse(json)
        assertEquals(4, fx.schemaVersion)
        assertEquals(2, fx.directionEvaluationsTotal)
        val dark = fx.directionEvaluations.first { it.dark }
        assertEquals("TREND", dark.directionSource)
        assertEquals("LONG", dark.resolvedDirection)
        // Known-timestamp regression: the exporter's AT TIME ZONE 'UTC' epoch must round-trip exactly
        // (2026-07-11T10:22:48Z — the first live dark row) regardless of any session timezone.
        assertEquals(1783938168000L, dark.evaluatedAtMs)
        assertEquals(1783938168000L, dark.featureAsOfMs)
        assertEquals(0.237841306132755, dark.evidence["slope4hPct"])
        val trading = fx.directionEvaluations.first { !it.dark }
        assertEquals("COMMITTEE", trading.directionSource)
        assertNull(trading.resolvedDirection)
        assertNull(trading.featureAsOfMs)
        assertTrue(trading.evidence.isEmpty())
    }

    @Test
    fun `direction_evaluations row missing a REQUIRED key fails loudly (strict-DTO drift detector)`() {
        // 'dark' omitted — lane mixing would corrupt Gate B, so the parser must refuse, not default.
        val json = """
            {"schema_version":4,"cases":[],"direction_evaluations":[
              {"id":"ev-1","cycle_id":"c","symbol":"BTCUSDT","evaluated_at_ms":1,
               "direction_source":"TREND","execution_mode":"MARKET","resolved_direction":"LONG",
               "considered_direction":null,"score":0.1,"signal_price":100.0,
               "signal_price_observed_at_ms":null,"variant":"FOUR_HOUR","reason":null,
               "evidence":{},"feature_as_of_ms":1}
            ]}
        """.trimIndent()
        assertThrows(Exception::class.java) { ReplayFixture.parse(json) }
    }

    @Test
    fun `unsupported future schema_version fails loudly instead of being half-read`() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            ReplayFixture.parse("""{"schema_version":5,"cases":[]}""")
        }
        assertTrue(ex.message!!.contains("schema_version=5"))
    }

    @Test
    fun `schema_version zero fails loudly`() {
        assertThrows(IllegalArgumentException::class.java) {
            ReplayFixture.parse("""{"schema_version":0,"cases":[]}""")
        }
    }
}
