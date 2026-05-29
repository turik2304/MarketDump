-- MarketDump health / ops / funnel diagnostics. Read-only: bash scripts/db-query.sh < .../health.sql

\echo === 1. table row counts (cheap state overview) ===
select relname as table, n_live_tup as approx_rows
from pg_stat_user_tables order by n_live_tup desc;

\echo === 2. market data freshness by source/type (is ingestion alive + recent?) ===
select source, event_type, count(*) n, max(timestamp) last_seen
from market_events group by source, event_type order by source, event_type;
select source, count(*) last_20min, max(timestamp) latest
from market_events where timestamp > now() - interval '20 minutes' group by source;

\echo === 3. telemetry by severity x type (last 24h) — WARN/ERROR should be ~0 ===
select severity, event_type, count(*) n, max(timestamp) last
from telemetry_events where timestamp > now() - interval '24 hours'
group by severity, event_type order by severity desc, n desc;

\echo === 4. recent WARN/ERROR detail ===
select timestamp, severity, module, left(message, 120) msg
from telemetry_events where severity in ('WARN','ERROR')
order by timestamp desc limit 25;

\echo === 5. cycle outcomes (started vs completed vs skipped) — are cycles running + producing? ===
select event_type, count(*) n, max(timestamp) last
from telemetry_events
where event_type in ('CYCLE_STARTED','CYCLE_COMPLETED','CYCLE_SKIPPED_ZERO_EQUITY',
                     'CYCLE_SKIPPED_SPEND_CAP','TRADE_EXECUTED','TRADE_REJECTED',
                     'OUTCOME_RECONCILED','CALIBRATION_SNAPSHOT_WRITTEN')
group by event_type order by event_type;

\echo === 6. provider failures + AI latency (last 24h) ===
select provider, model_id, count(*) n, max(left(message,80)) sample
from telemetry_events where event_type = 'PROVIDER_FAILED'
  and timestamp > now() - interval '24 hours'
group by provider, model_id order by n desc;

\echo === 7. AI call audit summary (cost/tokens/latency by provider, last 24h) ===
select provider, status, count(*) calls,
       round(sum(cost_usd)::numeric, 4) cost_usd,
       sum(input_tokens) in_tok, sum(output_tokens) out_tok,
       round(avg(latency_ms)) avg_latency_ms
from ai_call_audits where timestamp > now() - interval '24 hours'
group by provider, status order by provider, status;

\echo === 8. AI decision quality this cycle set — confidence vs the 0.6 gate (per provider) ===
select provider, count(*) n,
       round(avg(confidence_score)::numeric, 3) avg_conf,
       round(min(confidence_score)::numeric, 3) min_conf,
       round(max(confidence_score)::numeric, 3) max_conf,
       count(*) filter (where confidence_score >= 0.6) at_or_above_gate
from analysis_results group by provider order by provider;

\echo === 9. fallbacks active/historical (TRADING_HALTED / AI_PROVIDERS_UNAVAILABLE / soft-degrade) ===
select trigger, mode, activated_at, expires_at, description from fallback_states;
select timestamp, event_type, left(message,100) msg from telemetry_events
where event_type in ('FALLBACK_ACTIVATED','FALLBACK_DEACTIVATED') order by timestamp desc limit 15;

\echo === 10. Santiment quota pressure (data-source health) ===
select timestamp, event_type, left(message,100) msg from telemetry_events
where event_type like 'SANTIMENT_%' order by timestamp desc limit 15;
