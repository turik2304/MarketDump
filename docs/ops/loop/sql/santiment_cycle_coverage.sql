-- Santiment value measurement 1/2 (READ-ONLY; ledger §"Santiment / AI-consensus challenge"):
-- on-chain COVERAGE + FRESHNESS per analysis cycle — what fraction of committee cycles actually
-- had non-empty, recent on-chain context, and how stale it typically was.
--
-- Run: bash scripts/db-query.sh < docs/ops/loop/sql/santiment_cycle_coverage.sql
--
-- Interpretation feeds the Flip-1+1wk cancellation decision point: near-zero coverage or
-- chronically stale metrics = the enrichment was thinner than even the twin result assumed.
WITH cycles AS (
  SELECT DISTINCT ar.cycle_id, ar.primary_symbol AS symbol, max(ar.timestamp) AS cycle_ts
  FROM analysis_results ar
  WHERE ar.primary_symbol IS NOT NULL
  GROUP BY ar.cycle_id, ar.primary_symbol
),
coverage AS (
  SELECT
    c.cycle_id,
    c.symbol,
    c.cycle_ts,
    (SELECT count(*) FROM market_events m
      WHERE m.symbol = c.symbol AND m.event_type = 'ON_CHAIN_METRIC' AND m.timestamp <= c.cycle_ts
        AND m.timestamp > c.cycle_ts - interval '24 hours') AS onchain_rows_24h,
    (SELECT extract(epoch FROM (c.cycle_ts - max(m.timestamp)))/3600.0 FROM market_events m
      WHERE m.symbol = c.symbol AND m.event_type = 'ON_CHAIN_METRIC' AND m.timestamp <= c.cycle_ts) AS latest_age_hours
  FROM cycles c
)
SELECT
  count(*) AS cycle_symbol_units,
  count(*) FILTER (WHERE onchain_rows_24h > 0) AS with_fresh_24h,
  round(100.0 * count(*) FILTER (WHERE onchain_rows_24h > 0) / count(*), 1) AS fresh_coverage_pct,
  round(percentile_cont(0.5) WITHIN GROUP (ORDER BY latest_age_hours)::numeric, 2) AS p50_age_hours,
  round(percentile_cont(0.9) WITHIN GROUP (ORDER BY latest_age_hours)::numeric, 2) AS p90_age_hours,
  round(avg(onchain_rows_24h), 1) AS avg_rows_24h
FROM coverage;
