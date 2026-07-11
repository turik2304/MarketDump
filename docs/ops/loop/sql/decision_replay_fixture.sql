-- Offline decision-replay fixture exporter (READ-ONLY).
--
-- Emits ONE compact JSON object matching ReplayFixture
-- (app/src/main/kotlin/com/marketdump/app/backtest/decision/DecisionReplayFixture.kt). One `cases` entry per
-- OPEN_LONG / OPEN_SHORT decision that HAS a realized outcome and a non-null source_cycle_id, PLUS a
-- `non_actions` array of REJECTED directional decisions (committee leaned LONG/SHORT but the gate said
-- NoAction) for the eval-only `--mode=restraint` value-of-restraint measure (Increment 2), PLUS (schema v3) a
-- `candidate_points` array — the FULL considered (cycle, symbol) decision space with each provider's RAW signals
-- for the symbol, for the eval-only `--mode=candidate-set` backtest (Loop 36). The harness resolves votes + the
-- consensus gate with EXACT ProviderVoteResolver semantics from those raw signals (the `cases.providers`
-- projection is only an approximation — see its note). Votes are entry-time metadata, NOT outcomes (oracle-safe).
--
-- Run via scripts/export-decision-replay-fixture.sh, which pipes this through scripts/db-query.sh
-- (forces `default_transaction_read_only = on`). This file NEVER writes; the replay harness reads only the
-- exported local JSON, never the prod DB, at compute time (ADR-006 eval-only rail).
--
-- NOTE: decisions with a NULL source_cycle_id are EXCLUDED (the provider-vote join would be untrustworthy);
-- they are simply absent from the fixture, so totalCases in the report reflects only included trades.
\pset format unaligned
\pset tuples_only on

SELECT jsonb_build_object(
  'schema_version', 4,
  'generated_at_utc', to_char((now() AT TIME ZONE 'UTC'), 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
  'source_query', 'docs/ops/loop/sql/decision_replay_fixture.sql',
  -- Honesty diagnostic: OPEN trades with a realized outcome but NO source_cycle_id are excluded below
  -- (the provider join would be untrustworthy). Surfaced so the report can show what the fixture omitted.
  'excluded_missing_cycle_id', (
    SELECT count(*) FROM decisions d2 JOIN decision_outcomes o2 ON o2.decision_id = d2.id
    WHERE d2.decision_type IN ('OPEN_LONG', 'OPEN_SHORT') AND d2.source_cycle_id IS NULL
  ),
  -- non_actions: REJECTED directional decisions (Increment 2 restraint measure). No FK to decisions/cycles
  -- exists on this table, so it is a standalone scalar subquery. Epoch via `AT TIME ZONE 'UTC'` to match the
  -- decision export below (session-tz-independent). Only LONG/SHORT rows with a usable entry are emitted; the
  -- excluded count (NEUTRAL / non-positive entry) is surfaced for honesty.
  'non_actions_total', (SELECT count(*) FROM non_actions),
  'excluded_non_actions_neutral_or_no_entry', (
    SELECT count(*) FROM non_actions n2
    WHERE n2.considered_direction NOT IN ('LONG', 'SHORT')
       OR n2.hypothetical_entry_price IS NULL OR n2.hypothetical_entry_price <= 0
  ),
  'non_actions', COALESCE((
    SELECT jsonb_agg(jsonb_build_object(
      'non_action_id', n.id,
      'symbol', n.symbol,
      'considered_direction', n.considered_direction,
      'rejection_reason', n.rejection_reason,
      -- Nullable since v2: trend-sourced rejections carry no AI confidence.
      'signal_confidence', n.signal_confidence,
      -- Exact cycle link (v2) — kills the ±10m heuristic for new rows; NULL on historical rows.
      'cycle_id', n.cycle_id,
      'direction_source', n.direction_source,
      'execution_mode', n.execution_mode,
      'direction_strength', n.direction_strength,
      'entry_time_utc', to_char((n.timestamp AT TIME ZONE 'UTC'), 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
      'entry_time_ms', (extract(epoch FROM (n.timestamp AT TIME ZONE 'UTC')) * 1000)::bigint,
      'hypothetical_entry_price', n.hypothetical_entry_price,
      'hypothetical_outcome_percent', n.hypothetical_outcome_percent,
      'reviewed_at_ms', CASE WHEN n.reviewed_at IS NULL THEN NULL
        ELSE (extract(epoch FROM (n.reviewed_at AT TIME ZONE 'UTC')) * 1000)::bigint END
    ) ORDER BY n.timestamp)
    FROM non_actions n
    WHERE n.considered_direction IN ('LONG', 'SHORT') AND n.hypothetical_entry_price > 0
  ), '[]'::jsonb),
  -- candidate_points (schema v3): the FULL considered decision space for the eval-only `--mode=candidate-set`
  -- backtest. One entry per (cycle, primary_symbol) unit, with each provider's RAW signals for that symbol so the
  -- harness resolves votes + the consensus gate with EXACT ProviderVoteResolver semantics (count LONG/SHORT,
  -- NEUTRAL on tie, avg matching-direction confidence) — the `cases.providers` projection above is only a
  -- strongest-signal approximation. `has_taken` EXACT-matches the taken set via decisions.source_cycle_id;
  -- population gating (>=2 resolved providers + non-tied majority) is applied IN the harness, not here. A provider
  -- with no directional/NEUTRAL signal for the symbol is omitted (mirrors resolveVote returning null). Standalone
  -- scalar subquery (no dependency on the taken-cases FROM clause).
  'candidate_points', COALESCE((
    SELECT jsonb_agg(jsonb_build_object(
      'cycle_id', u.cycle_id,
      'symbol', u.symbol,
      'decision_ts_ms', u.ts_ms,
      'has_taken', u.has_taken,
      'providers', u.providers
    ) ORDER BY u.ts_ms, u.symbol)
    FROM (
      SELECT
        a.cycle_id,
        a.primary_symbol AS symbol,
        -- decision_ts = max analysis ts over ALL of this (cycle, symbol)'s providers INCLUDING no-signal ones:
        -- the live committee waits for EVERY provider before deciding, so dropping no-signal rows here would
        -- anchor the entry earlier than the real decision and fill from a not-yet-tradable candle. Filter
        -- no-signal providers OUT of the `providers` array (below), NOT out of the timestamp aggregate.
        (extract(epoch FROM (max(a.ts) AT TIME ZONE 'UTC')) * 1000)::bigint AS ts_ms,
        EXISTS (
          SELECT 1 FROM decisions d
          WHERE d.source_cycle_id = a.cycle_id AND d.symbol = a.primary_symbol
            AND d.decision_type IN ('OPEN_LONG', 'OPEN_SHORT')
        ) AS has_taken,
        COALESCE(
          jsonb_agg(jsonb_build_object(
            'provider', a.provider,
            'model_id', a.model_id,
            'signals', a.signals
          ) ORDER BY a.model_id) FILTER (WHERE jsonb_array_length(a.signals) > 0),
          '[]'::jsonb
        ) AS providers
      FROM (
        -- Latest analysis row per (cycle, primary_symbol, model) — mirrors DecisionEngineImpl's per-model dedup —
        -- carrying that row's signals for its primary_symbol (LONG/SHORT/NEUTRAL only; '[]' if it abstained).
        SELECT DISTINCT ON (ar.cycle_id, ar.primary_symbol, ar.model_id)
          ar.cycle_id,
          ar.primary_symbol,
          ar.model_id,
          ar.provider,
          ar.timestamp AS ts,
          COALESCE((
            SELECT jsonb_agg(jsonb_build_object(
              'direction', s->>'direction',
              'confidence', COALESCE((s->>'confidence')::float8, 0.0)
            ))
            FROM jsonb_array_elements(COALESCE(ar.payload->'signals', '[]'::jsonb)) s
            WHERE s->>'symbol' = ar.primary_symbol AND s->>'direction' IN ('LONG', 'SHORT', 'NEUTRAL')
          ), '[]'::jsonb) AS signals
        FROM analysis_results ar
        WHERE ar.primary_symbol IS NOT NULL
        ORDER BY ar.cycle_id, ar.primary_symbol, ar.model_id, ar.timestamp DESC
      ) a
      GROUP BY a.cycle_id, a.primary_symbol
      -- Emit the unit only if at least one provider signaled for the symbol (a unit where every provider
      -- abstained is not actionable). The harness's >=2-resolved-provider gate filters the rest.
      HAVING count(*) FILTER (WHERE jsonb_array_length(a.signals) > 0) > 0
    ) u
  ), '[]'::jsonb),
  -- direction_evaluations (schema v4): the gate-free direction-evaluation journal — BOTH lanes.
  -- dark=true = the DARK trend lane journaled BEFORE every live gate (the Gate-B population);
  -- dark=false = the trading lane (the observed committee/trend comparator). Every epoch is absolute
  -- UTC ms via AT TIME ZONE 'UTC' (session-tz-independent — parity with every section above; a bare
  -- extract(epoch ...) would depend on the DB session timezone). evidence passes through as a jsonb
  -- object of numeric fields, COALESCE'd to {} so the parser's REQUIRED key can never go missing.
  'direction_evaluations_total', (SELECT count(*) FROM direction_evaluations),
  'direction_evaluations', COALESCE((
    SELECT jsonb_agg(jsonb_build_object(
      'id', e.id,
      'cycle_id', e.cycle_id,
      'symbol', e.symbol,
      'evaluated_at_ms', (extract(epoch FROM (e.evaluated_at AT TIME ZONE 'UTC')) * 1000)::bigint,
      'direction_source', e.direction_source,
      'execution_mode', e.execution_mode,
      'resolved_direction', e.resolved_direction,
      'considered_direction', e.considered_direction,
      'score', e.score,
      'signal_price', e.signal_price,
      'signal_price_observed_at_ms', CASE WHEN e.signal_price_observed_at IS NULL THEN NULL
        ELSE (extract(epoch FROM (e.signal_price_observed_at AT TIME ZONE 'UTC')) * 1000)::bigint END,
      'variant', e.variant,
      'reason', e.reason,
      'evidence', COALESCE(e.evidence, '{}'::jsonb),
      'feature_as_of_ms', CASE WHEN e.feature_as_of IS NULL THEN NULL
        ELSE (extract(epoch FROM (e.feature_as_of AT TIME ZONE 'UTC')) * 1000)::bigint END,
      'dark', e.dark
    ) ORDER BY e.evaluated_at, e.symbol, e.dark)
    FROM direction_evaluations e
  ), '[]'::jsonb),
  'cases', COALESCE(jsonb_agg(c ORDER BY (c->>'entry_time_ms')::bigint), '[]'::jsonb)
)
FROM (
  SELECT jsonb_build_object(
    'decision_id', d.id,
    'cycle_id', d.source_cycle_id,
    'symbol', d.symbol,
    'direction', CASE d.decision_type WHEN 'OPEN_LONG' THEN 'LONG' WHEN 'OPEN_SHORT' THEN 'SHORT' END,
    'entry_time_utc', to_char((d.timestamp AT TIME ZONE 'UTC'), 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
    -- AT TIME ZONE 'UTC' interprets the stored wall-clock (timestamp without tz, persisted as UTC) as UTC
    -- so the epoch is absolute — matches scripts/erchop_precheck.py's calendar.timegm (parity).
    'entry_time_ms', (extract(epoch FROM (d.timestamp AT TIME ZONE 'UTC')) * 1000)::bigint,
    'entry_price', (d.payload->>'entryPrice')::float8,
    'stop_loss_price', (d.payload->>'stopLossPrice')::float8,
    'target_price', (d.payload->>'targetPrice')::float8,
    'position_size_percent', (d.payload->>'positionSizePercent')::float8,
    -- Nullable since v2: non-committee decisions stamp no consensus (key stays present).
    'consensus_score', (d.payload->>'consensusScore')::float8,
    -- v2 cohort stamps; NULL = committee/market (all historical rows). Lets replay modes
    -- segment committee vs trend AND market vs maker cohorts instead of silently mixing them.
    'direction_source', d.payload->>'directionSource',
    'execution_mode', d.payload->>'executionMode',
    'risk_score', (d.payload->>'riskScore')::float8,
    'providers', COALESCE((
      SELECT jsonb_agg(jsonb_build_object(
        'provider', a.provider,
        'model_id', a.model_id,
        'confidence_score', a.confidence_score,
        'signal_direction', sig.dir,
        'signal_confidence', sig.conf
      ) ORDER BY a.model_id)
      FROM (
        -- Latest analysis row per model FOR THIS SYMBOL in the cycle. cycle_id is shared across symbols
        -- (a cycle analyzes BTC+ETH ⇒ ~6 rows), so DISTINCT ON (model_id) MUST be scoped by primary_symbol
        -- or it could pick another symbol's row. NOTE: signal_direction/confidence below is the per-provider
        -- DIRECTIONAL signal scoped to the symbol — an APPROXIMATION of the live ProviderVoteResolver (it
        -- does NOT replicate its NEUTRAL-tie counting); the replay's vote features are documented as such.
        SELECT DISTINCT ON (ar.model_id) ar.model_id, ar.provider, ar.confidence_score, ar.payload
        FROM analysis_results ar
        WHERE ar.cycle_id = d.source_cycle_id
          AND (ar.primary_symbol = d.symbol OR ar.primary_symbol IS NULL)
        ORDER BY ar.model_id, (ar.primary_symbol = d.symbol) DESC NULLS LAST, ar.timestamp DESC
      ) a
      LEFT JOIN LATERAL (
        -- The provider's strongest directional signal for THIS symbol (null if it abstained).
        SELECT s->>'direction' AS dir, (s->>'confidence')::float8 AS conf
        FROM jsonb_array_elements(COALESCE(a.payload->'signals', '[]'::jsonb)) s
        WHERE s->>'symbol' = d.symbol AND s->>'direction' IN ('LONG','SHORT')
        ORDER BY (s->>'confidence')::float8 DESC NULLS LAST
        LIMIT 1
      ) sig ON true
    ), '[]'::jsonb),
    'outcome', jsonb_build_object(
      'exit_reason', o.exit_reason,
      'pnl_percent', o.pnl_percent,
      'duration_seconds', o.duration_seconds,
      'exit_time_utc', to_char((o.closed_at AT TIME ZONE 'UTC'), 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
      -- DUAL no-lookahead cutoff for RAG-memory retrieval: closed_at = exchange close; created_at = when the
      -- reconciler RECORDED the outcome (knowledge time, can lag close). Both as absolute epoch-ms (UTC).
      'exit_time_ms', (extract(epoch FROM (o.closed_at AT TIME ZONE 'UTC')) * 1000)::bigint,
      'outcome_created_at_ms', (extract(epoch FROM (o.created_at AT TIME ZONE 'UTC')) * 1000)::bigint,
      'max_drawdown_percent', (o.payload->>'maxDrawdown')::float8,
      'max_profit_percent', (o.payload->>'maxProfit')::float8
    )
  ) AS c
  FROM decisions d
  JOIN decision_outcomes o ON o.decision_id = d.id
  WHERE d.decision_type IN ('OPEN_LONG','OPEN_SHORT')
    AND d.source_cycle_id IS NOT NULL
) sub;
