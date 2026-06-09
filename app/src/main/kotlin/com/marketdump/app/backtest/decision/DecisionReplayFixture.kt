package com.marketdump.app.backtest.decision

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Eval-only, FLAT fixture for the offline decision-replay harness (NOT the production `core` DTOs).
 *
 * Deliberately a minimal, strict, `@SerialName`-pinned projection of exactly what a replay needs, so
 * (a) it is decoupled from prod-DTO drift, and (b) the entry-time facts are STRUCTURALLY separated from
 * the realized [ReplayOutcome] — the candidate policy is handed only entry-time features + provider votes
 * and can never read the outcome (oracle-safety by construction; see [ReplayPolicy]).
 *
 * Produced ONCE, read-only, by `docs/ops/loop/sql/decision_replay_fixture.sql` via
 * `scripts/export-decision-replay-fixture.sh`. The harness reads this file; it NEVER opens a DB
 * connection at compute time (ADR-006 eval-only rail).
 */
@Serializable
data class ReplayFixture(
    @SerialName("schema_version") val schemaVersion: Int,
    @SerialName("generated_at_utc") val generatedAtUtc: String = "",
    @SerialName("source_query") val sourceQuery: String = "",
    /**
     * OPEN trades with a realized outcome but no source_cycle_id, excluded by the exporter. NULLABLE so an
     * older fixture predating this field reads as null ("unknown") rather than a misleading 0 — the current
     * exporter always emits it, so a real export shows the true count.
     */
    @SerialName("excluded_missing_cycle_id") val excludedMissingCycleId: Int? = null,
    @SerialName("cases") val cases: List<ReplayCase>,
) {
    companion object {
        const val SCHEMA_VERSION = 1

        // ignoreUnknownKeys: the exporter may add diagnostic columns over time; the harness must not
        // break on a superset. isLenient stays false — malformed JSON should fail loudly.
        private val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = false
        }

        fun parse(text: String): ReplayFixture = JSON.decodeFromString(serializer(), text)
    }
}

/** One historical TAKEN trade: entry-time facts, per-provider votes, and the realized outcome. */
@Serializable
data class ReplayCase(
    @SerialName("decision_id") val decisionId: String,
    @SerialName("cycle_id") val cycleId: String,
    @SerialName("symbol") val symbol: String,
    /** "LONG" | "SHORT" (OPEN_LONG/OPEN_SHORT only — the fixture excludes closes/holds). */
    @SerialName("direction") val direction: String,
    @SerialName("entry_time_utc") val entryTimeUtc: String = "",
    /** Epoch-millis of the entry decision, UTC. The replay's lookahead anchor + UTC-day block key. */
    @SerialName("entry_time_ms") val entryTimeMs: Long,
    @SerialName("entry_price") val entryPrice: Double,
    @SerialName("stop_loss_price") val stopLossPrice: Double,
    @SerialName("target_price") val targetPrice: Double,
    // Required (no defaults): the exporter always emits these, and a missing value should fail the replay
    // loudly rather than silently scoring `minconf`/consensus features off 0/empty (strict-DTO rail).
    @SerialName("position_size_percent") val positionSizePercent: Double,
    @SerialName("consensus_score") val consensusScore: Double,
    @SerialName("risk_score") val riskScore: Double,
    @SerialName("providers") val providers: List<ProviderRow>,
    @SerialName("outcome") val outcome: ReplayOutcome,
)

/** A single provider's vote in the cycle that produced the decision (entry-time). */
@Serializable
data class ProviderRow(
    @SerialName("provider") val provider: String,
    @SerialName("model_id") val modelId: String,
    @SerialName("confidence_score") val confidenceScore: Double,
    /** The provider's directional signal for this symbol: "LONG"/"SHORT"/"NEUTRAL", or null if it abstained. */
    @SerialName("signal_direction") val signalDirection: String? = null,
    @SerialName("signal_confidence") val signalConfidence: Double? = null,
)

/**
 * Realized outcome of the TAKEN trade. Held by [ReplayCase] for scoring but NEVER passed to a
 * [ReplayPolicy] — a candidate filter must decide from entry-time data only.
 */
@Serializable
data class ReplayOutcome(
    @SerialName("exit_reason") val exitReason: String,
    @SerialName("pnl_percent") val pnlPercent: Double,
    @SerialName("duration_seconds") val durationSeconds: Long = 0,
    @SerialName("exit_time_utc") val exitTimeUtc: String? = null,
    /**
     * Epoch-millis of the exchange CLOSE (UTC). With [outcomeCreatedAtMs] this forms the DUAL no-lookahead
     * cutoff for RAG-memory retrieval: a past trade is a visible "memory" for a candidate only if BOTH
     * predate the candidate's entry. NULLABLE so a legacy fixture predating this field reads as null — the
     * memory policy then REFUSES to run (fail-loud) rather than silently retrieving with unknown timing.
     */
    @SerialName("exit_time_ms") val exitTimeMs: Long? = null,
    /**
     * Epoch-millis when the bot's reconciler RECORDED this outcome (UTC) — the KNOWLEDGE time, which can lag
     * [exitTimeMs]. Required (with it) so a replay never "knows" an outcome before the live bot reconciled it.
     * NULLABLE for legacy fixtures; the memory policy refuses to run when it is missing.
     */
    @SerialName("outcome_created_at_ms") val outcomeCreatedAtMs: Long? = null,
    @SerialName("max_drawdown_percent") val maxDrawdownPercent: Double? = null,
    @SerialName("max_profit_percent") val maxProfitPercent: Double? = null,
)
