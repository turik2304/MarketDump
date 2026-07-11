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
    /**
     * REJECTED directional decisions (the gate said NoAction though a LONG/SHORT was considered) — the
     * population for the eval-only `--mode=restraint` value-of-restraint measure (Increment 2). Optional +
     * defaulted so a legacy v1 fixture (no non_actions section) still parses; restraint mode errors loudly
     * when it is empty.
     */
    @SerialName("non_actions") val nonActions: List<ReplayNonAction> = emptyList(),
    /** Honesty diagnostics from the non_actions export: total rows seen, and those excluded (NEUTRAL / no entry). */
    @SerialName("non_actions_total") val nonActionsTotal: Int? = null,
    @SerialName("excluded_non_actions_neutral_or_no_entry") val excludedNonActionsNeutralOrNoEntry: Int? = null,
    /**
     * The FULL considered decision space (schema v3) — one entry per (cycle, symbol) unit reconstructed from
     * `analysis_results`, carrying each provider's RAW directional/NEUTRAL signals for the symbol so the harness
     * can resolve votes + the consensus gate with EXACT [com.marketdump.strategy.ProviderVoteResolver] semantics
     * (the `cases.providers` projection is only an approximation — see the SQL). Population gating (≥2 resolved
     * providers + non-tied majority) is applied IN the harness, not the export. Optional + defaulted so a legacy
     * v1/v2 fixture still parses; `--mode=candidate-set` errors loudly when it is empty.
     */
    @SerialName("candidate_points") val candidatePoints: List<ReplayCandidatePoint> = emptyList(),
    /**
     * The gate-free direction-evaluation journal (schema v4) — one row per (cycle, symbol, lane) from
     * `direction_evaluations`: the DARK trend lane (`dark=true`, journaled BEFORE every live gate — the
     * Gate-B population) and the TRADING lane (`dark=false` — the observed committee/trend comparator).
     * Optional + defaulted so v1–v3 fixtures still parse; `--mode=trend-sweep` / `--mode=maker-fill`
     * REQUIRE schema 4 and a non-empty section, erroring loudly otherwise.
     */
    @SerialName("direction_evaluations") val directionEvaluations: List<ReplayDirectionEvaluation> = emptyList(),
    /** Honesty diagnostic from the v4 export: total journal rows seen (before any export-side exclusion). */
    @SerialName("direction_evaluations_total") val directionEvaluationsTotal: Int? = null,
) {
    companion object {
        const val SCHEMA_VERSION = 4

        /** Oldest schema this parser still accepts (all newer sections are optional-defaulted). */
        const val MIN_SCHEMA_VERSION = 1

        // ignoreUnknownKeys: the exporter may add diagnostic columns over time; the harness must not
        // break on a superset. isLenient stays false — malformed JSON should fail loudly.
        private val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = false
        }

        /**
         * Parse + VERSION-GATE: schemas [MIN_SCHEMA_VERSION]..[SCHEMA_VERSION] parse (newer sections are
         * optional-defaulted, unknown additive keys ignored); anything outside fails loudly — a future v5
         * fixture must never be silently half-read by an old harness (Codex plan review).
         */
        fun parse(text: String): ReplayFixture {
            val fixture = JSON.decodeFromString(serializer(), text)
            require(fixture.schemaVersion in MIN_SCHEMA_VERSION..SCHEMA_VERSION) {
                "Unsupported fixture schema_version=${fixture.schemaVersion} — this harness supports " +
                    "$MIN_SCHEMA_VERSION..$SCHEMA_VERSION. Re-export with the matching " +
                    "docs/ops/loop/sql/decision_replay_fixture.sql or upgrade the harness."
            }
            return fixture
        }
    }
}

/**
 * One `direction_evaluations` journal row (schema v4). CRITICAL keys are REQUIRED (no silent defaults):
 * a fixture missing them fails loudly (strict-DTO — exporter-drift detector). Nullable-but-required keys
 * mirror the table's nullable columns: the KEY must be present, the value may be null.
 */
@Serializable
data class ReplayDirectionEvaluation(
    @SerialName("id") val id: String,
    @SerialName("cycle_id") val cycleId: String,
    @SerialName("symbol") val symbol: String,
    /** Epoch-millis (UTC) when the lane resolved — the row's signal time + UTC-day block key. */
    @SerialName("evaluated_at_ms") val evaluatedAtMs: Long,
    /** "COMMITTEE" | "TREND". */
    @SerialName("direction_source") val directionSource: String,
    /** "MARKET" | "MAKER_FIRST". */
    @SerialName("execution_mode") val executionMode: String,
    /** "LONG"/"SHORT" when directional; null on NoDirection rows (then [reason]/[consideredDirection] apply). */
    @SerialName("resolved_direction") val resolvedDirection: String?,
    /** Pre-veto direction on veto rows (floor / daily disagreement); null otherwise. */
    @SerialName("considered_direction") val consideredDirection: String?,
    /** Source-native score: |slope| (trend) or avg confidence (committee). Nullable. */
    @SerialName("score") val score: Double?,
    @SerialName("signal_price") val signalPrice: Double?,
    @SerialName("signal_price_observed_at_ms") val signalPriceObservedAtMs: Long?,
    /** Trend variant ("FOUR_HOUR"/...) on TREND rows; null on committee rows. */
    @SerialName("variant") val variant: String?,
    /** NoDirection/rejection reason wire string; null on clean directional rows. */
    @SerialName("reason") val reason: String?,
    /** Evidence map (e.g. slope4hPct/slopeFloorPct). The exporter COALESCEs to {} — required key. */
    @SerialName("evidence") val evidence: Map<String, Double>,
    /** Epoch-millis feature cutoff (resolution-stamped as-of); null on committee rows. */
    @SerialName("feature_as_of_ms") val featureAsOfMs: Long?,
    /** true = the gate-free dark trend lane; false = the trading lane. REQUIRED — lane mixing corrupts Gate B. */
    @SerialName("dark") val dark: Boolean,
)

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
    // Required-but-NULLABLE since v2: non-committee decisions have no consensus (a fabricated
    // 1.0 would corrupt the consensus feature); the key must still be present (strict-DTO).
    @SerialName("consensus_score") val consensusScore: Double?,
    /** v2 cohort stamps; null = committee/market (historical). Replay modes segment cohorts by these. */
    @SerialName("direction_source") val directionSource: String? = null,
    @SerialName("execution_mode") val executionMode: String? = null,
    @SerialName("risk_score") val riskScore: Double,
    @SerialName("providers") val providers: List<ProviderRow>,
    @SerialName("outcome") val outcome: ReplayOutcome,
)

/**
 * One historical REJECTED directional decision (a `non_actions` row): the committee leaned a direction but the
 * gate produced NoAction. The eval-only restraint measure re-simulates this would-be trade FRESH from public
 * klines (NOT [hypotheticalOutcomePercent]) through the SAME exit+cost model the horse race uses.
 */
@Serializable
data class ReplayNonAction(
    @SerialName("non_action_id") val nonActionId: String,
    @SerialName("symbol") val symbol: String,
    /** "LONG" | "SHORT" — the considered direction (the exporter excludes NEUTRAL / no-entry rows). */
    @SerialName("considered_direction") val consideredDirection: String,
    /** The gate reason — classified (Consensus / Average confidence ⇒ the conviction gate) to scope the measure. */
    @SerialName("rejection_reason") val rejectionReason: String,
    /**
     * Nullable since v2 (trend-sourced rejections carry NO AI confidence) but REQUIRED as a key:
     * no default, so a fixture missing the key fails loudly (strict-DTO — exporter-drift detector).
     */
    @SerialName("signal_confidence") val signalConfidence: Double?,
    /** Exact cycle link (v2) — enables cycle-exact rejected reconciliation; null on historical rows. */
    @SerialName("cycle_id") val cycleId: String? = null,
    /** v2 cohort stamps; null = committee/market (historical rows). */
    @SerialName("direction_source") val directionSource: String? = null,
    @SerialName("execution_mode") val executionMode: String? = null,
    /** Source-native strength (trend |slope|); null for committee rows. */
    @SerialName("direction_strength") val directionStrength: Double? = null,
    @SerialName("entry_time_utc") val entryTimeUtc: String = "",
    /** Epoch-millis of the rejected decision, UTC — the lookahead anchor + UTC-day block key. */
    @SerialName("entry_time_ms") val entryTimeMs: Long,
    /** Live would-be entry recorded at decision time. Parity/diagnostic ONLY — the sim fills from klines. */
    @SerialName("hypothetical_entry_price") val hypotheticalEntryPrice: Double,
    /** Live recorded forward score (~6h live horizon) — DIAGNOSTIC ONLY; restraint recomputes fresh at the fixed horizon. */
    @SerialName("hypothetical_outcome_percent") val hypotheticalOutcomePercent: Double? = null,
    @SerialName("reviewed_at_ms") val reviewedAtMs: Long? = null,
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
 * One (cycle, symbol) decision point in the FULL considered space (schema v3) — the candidate-set backtest unit.
 * Carries each provider's RAW signals for the symbol (NOT a pre-resolved vote) so the harness applies EXACT
 * [com.marketdump.strategy.ProviderVoteResolver] + consensus-gate semantics ([CandidateGate]). Entry-time only:
 * the forward outcomes are simulated from PUBLIC klines at the [decisionTsMs] anchor (never a recorded outcome).
 */
@Serializable
data class ReplayCandidatePoint(
    @SerialName("cycle_id") val cycleId: String,
    @SerialName("symbol") val symbol: String,
    /** Epoch-millis of the analysis cycle (UTC) — the lookahead anchor + UTC-day block key for this point. */
    @SerialName("decision_ts_ms") val decisionTsMs: Long,
    /**
     * EXACT taken-reconciliation flag: a taken OPEN_LONG/OPEN_SHORT decision exists for this (cycle, symbol) via
     * `decisions.source_cycle_id`. The rejected reconciliation (vs `non_actions`) is HEURISTIC (no cycle_id there).
     */
    @SerialName("has_taken") val hasTaken: Boolean = false,
    @SerialName("providers") val providers: List<ReplayCandidateProvider>,
) {
    /** Stable per-point id for the random arm + paired-delta keying. */
    val pointId: String get() = "$cycleId:$symbol"
}

/** One provider's RAW signals for the unit's symbol (resolved to a vote in [CandidateGate], not at export). */
@Serializable
data class ReplayCandidateProvider(
    @SerialName("provider") val provider: String,
    @SerialName("model_id") val modelId: String,
    @SerialName("signals") val signals: List<ReplayCandidateSignal> = emptyList(),
)

/** One raw directional/NEUTRAL signal a provider emitted for the unit's symbol. */
@Serializable
data class ReplayCandidateSignal(
    /** "LONG" | "SHORT" | "NEUTRAL". */
    @SerialName("direction") val direction: String,
    /** Always emitted by the exporter (COALESCE 0.0 in SQL) ⇒ required, no default (strict-DTO: fail loud if absent). */
    @SerialName("confidence") val confidence: Double,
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
