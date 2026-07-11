-- Santiment value measurement 2/2 (READ-ONLY; ledger §"Santiment / AI-consensus challenge"):
-- UPPER BOUND on cycles where on-chain data was the ONLY persisted market data that could have
-- satisfied hasMarketData.
--
-- *** THIS IS AN UPPER BOUND, NOT A PROOF ***
-- Historical hasMarketData is NOT journaled: live kline fetches (the dominant satisfier) leave no
-- persisted trace, market_events lacks an ingestion timestamp, and the context builder's actual
-- window contents were never recorded. A cycle listed here had no OTHER persisted market_events in
-- its lookback window — the live worker almost certainly still had klines/prices from REST. Expect
-- ~0 rows; a large count would still only be an upper bound on santiment mattering.
--
-- Run: bash scripts/db-query.sh < docs/ops/loop/sql/santiment_only_has_market_data.sql
WITH cycles AS (
  SELECT DISTINCT ar.cycle_id, ar.primary_symbol AS symbol, max(ar.timestamp) AS cycle_ts
  FROM analysis_results ar
  WHERE ar.primary_symbol IS NOT NULL
  GROUP BY ar.cycle_id, ar.primary_symbol
)
SELECT
  count(*) AS cycle_symbol_units,
  count(*) FILTER (
    WHERE EXISTS (SELECT 1 FROM market_events m
      WHERE m.symbol = c.symbol AND m.event_type = 'ON_CHAIN_METRIC'
        AND m.timestamp <= c.cycle_ts AND m.timestamp > c.cycle_ts - interval '24 hours')
      AND NOT EXISTS (SELECT 1 FROM market_events m
      WHERE m.symbol = c.symbol AND m.event_type <> 'ON_CHAIN_METRIC'
        AND m.timestamp <= c.cycle_ts AND m.timestamp > c.cycle_ts - interval '24 hours')
  ) AS santiment_only_upper_bound
FROM cycles c;
