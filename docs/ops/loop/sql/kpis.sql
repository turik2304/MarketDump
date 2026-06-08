-- MarketDump money KPIs. Run read-only: bash scripts/db-query.sh < docs/ops/loop/sql/kpis.sql
-- Schema notes (verified 2026-05-29): money fields live in decision_outcomes (pnl_percent,
-- duration_seconds, portfolio_equity_at_close as columns; pnlAbsolute/entry/exit/maxDrawdown in
-- jsonb payload). NoActions are in non_actions (NOT decisions). symbol requires a join to decisions.
-- trading_mode is 'PAPER' or 'PRODUCTION' — set the filter to match the phase you're measuring.
-- HIT epsilon 0.2% mirrors SelfCalibrationWorker HIT_RATE_FLAT_EPSILON_PCT.

\echo === 0. payload encoding probe (expect "object"; if "string", wrap with (payload #>> '{}')::jsonb) ===
select jsonb_typeof(payload) from decision_outcomes limit 1;

\echo === 1. headline PnL (all closed trades) ===
select
  count(*)                                              as trades_closed,
  round(sum((payload->>'pnlAbsolute')::float)::numeric, 2) as pnl_usd_total,
  round(avg(pnl_percent)::numeric, 3)                   as expectancy_pct,
  round((count(*) filter (where pnl_percent > 0.2) * 100.0
        / nullif(count(*) filter (where abs(pnl_percent) > 0.2), 0))::numeric, 1) as win_rate_pct,
  round(avg(pnl_percent) filter (where pnl_percent > 0.2)::numeric, 3)  as avg_win_pct,
  round(avg(pnl_percent) filter (where pnl_percent < -0.2)::numeric, 3) as avg_loss_pct,
  round((sum(pnl_percent) filter (where pnl_percent > 0)
        / abs(nullif(sum(pnl_percent) filter (where pnl_percent < 0), 0)))::numeric, 2) as profit_factor,
  round(avg(duration_seconds)/60.0, 1)                  as avg_minutes_in_trade
from decision_outcomes
where exit_reason <> 'UNKNOWN';   -- and trading_mode = 'PAPER'  (uncomment to scope by phase)

\echo === 2. PnL per symbol ===
select d.symbol,
       count(*) as trades,
       round(sum((o.payload->>'pnlAbsolute')::float)::numeric, 2) as pnl_usd,
       round(avg(o.pnl_percent)::numeric, 3) as expectancy_pct
from decision_outcomes o join decisions d on d.id = o.decision_id
group by d.symbol order by pnl_usd desc nulls last;

\echo === 3. AI cost efficiency (cost per trade + cost/PnL) ===
with cost as (
  select d.id as decision_id, sum(a.cost_usd) as ai_cost
  from decisions d join ai_call_audits a on a.cycle_id = d.source_cycle_id
  where d.decision_type in ('OPEN_LONG','OPEN_SHORT')
  group by d.id)
select round(avg(ai_cost)::numeric, 4) as avg_ai_cost_per_trade,
       round(sum(ai_cost)::numeric, 2) as total_ai_cost_attributed
from cost;

\echo === 4. daily AI spend vs cap (cap = MARKETDUMP_AI_DAILY_SPEND_CAP_USD) ===
select round(sum(cost_usd)::numeric, 2) as spend_today_usd
from ai_call_audits
where timestamp >= date_trunc('day', now() at time zone 'utc');

\echo === 5. consensus pass rate (trades vs analysis cycles, approx) ===
select
  (select count(distinct source_cycle_id) from decisions
     where decision_type in ('OPEN_LONG','OPEN_SHORT')) as trade_cycles,
  (select count(distinct cycle_id) from analysis_results) as analysis_cycles,
  (select count(*) from non_actions)                      as non_actions_recorded;

\echo === 6. counterfactual: how would REJECTED would-be trades have done? (zero-risk gate tuning) ===
-- requires non_actions.hypothetical_outcome_percent to be backfilled (gap #8)
select considered_direction,
       count(*)                                        as rejected,
       round(avg(signal_confidence)::numeric, 3)       as avg_conf,
       count(hypothetical_outcome_percent)             as scored,
       round(avg(hypothetical_outcome_percent)::numeric, 3) as avg_hypothetical_pct,
       round((count(*) filter (where hypothetical_outcome_percent > 0.2) * 100.0
             / nullif(count(hypothetical_outcome_percent), 0))::numeric, 1) as hypothetical_win_rate
from non_actions group by considered_direction;

\echo === 7. per-model trust + per-signal calibration (drives consensus weighting) ===
select model_id, provider, hit_rate, average_pnl_percent, trust_weight, sample_count, measured_at
from model_performance
order by measured_at desc, model_id limit 20;
select signal_type, base_confidence, adjusted_confidence, hit_rate, sample_count
from signal_calibrations order by hit_rate desc nulls last;

\echo === 8. risk-adjusted return: Sharpe + Sortino (per-trade; annualized is a naive iid approx) ===
-- Per-trade Sharpe = mean(pnl_pct)/stddev_samp(pnl_pct). Sortino uses target-0 downside deviation
-- sqrt(avg(min(r,0)^2)) over ALL trades (canonical target semideviation). Annualized scales by
-- sqrt(trades/yr) where trades/yr = n * 31557600 / span_seconds — APPROX only (assumes iid, and is
-- unstable for short spans / small n). Per-trade columns are the honest primary metric.
with r as (
  select pnl_percent,
         extract(epoch from (max(closed_at) over () - min(closed_at) over ())) as span_seconds
  from decision_outcomes
  where exit_reason <> 'UNKNOWN'   -- and trading_mode = 'PAPER'  (uncomment to scope by phase)
)
select
  count(*)                                                              as n,
  round(avg(pnl_percent)::numeric, 4)                                  as mean_pct,
  round(stddev_samp(pnl_percent)::numeric, 4)                          as stddev_pct,
  round((avg(pnl_percent) / nullif(stddev_samp(pnl_percent), 0))::numeric, 3)             as sharpe_per_trade,
  round((avg(pnl_percent)
        / nullif(sqrt(avg(power(least(pnl_percent, 0), 2))), 0))::numeric, 3)             as sortino_per_trade,
  round((avg(pnl_percent) / nullif(stddev_samp(pnl_percent), 0)
        * sqrt(count(*) * 31557600.0 / nullif(max(span_seconds), 0)))::numeric, 2)        as sharpe_annualized_approx
from r;

\echo === 9. max drawdown from the realized-equity series (portfolio_equity_at_close by closed_at) ===
-- Per-closed-trade granularity: this is realized-equity drawdown at trade-close points. It does NOT
-- capture intra-trade troughs (no continuous equity series). running_peak = high-water mark to date.
with eq as (
  select closed_at,
         portfolio_equity_at_close as equity,
         max(portfolio_equity_at_close) over (
           order by closed_at rows between unbounded preceding and current row) as running_peak
  from decision_outcomes
  where exit_reason <> 'UNKNOWN'        -- and trading_mode = 'PAPER'  (uncomment to scope by phase)
    and portfolio_equity_at_close > 0   -- guard against unpopulated/zero rows
)
select
  count(*)                                                                    as points,
  round(max(running_peak)::numeric, 2)                                        as peak_equity_usd,
  round(min(equity - running_peak)::numeric, 2)                               as max_drawdown_usd,
  round(min((equity - running_peak) / nullif(running_peak, 0) * 100.0)::numeric, 2) as max_drawdown_pct
from eq;

\echo === STILL not isolated: intra-trade equity path / drawdown (sections 8-9 are per-closed-trade
\echo     granularity), and fees/slippage/funding (folded into pnl, not broken out). gaps #1-3,7. ===
