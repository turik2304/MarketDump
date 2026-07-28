# Flat-park deploy checklist (Loop 38, registered 2026-07-28)

Verification for the three park switches. Sequential — each step verified before the next.
SQL via `bash scripts/db-query.sh "..."` (read-only); container greps via operator-authorized ssh.
`v2-dark-deploy-checklist.md` stays historical (dark-accrual era); THIS file governs the park.

Record BEFORE any switch: UTC time, image SHA, open DEMO positions (runoff attribution),
`ai_call_audits` count, per-source `market_events` counts.

## PARK-1: `MARKETDUMP_AI_DAILY_SPEND_CAP_USD=0` (restart-only env change)

Boot greps (`docker logs --since 30m <app-container>`):

- `AppConfig resolved:` line shows `aiDailySpendCapUsd=0.0`, `analysisEnabled=true`,
  `directionSource=COMMITTEE(variant:FOUR_HOUR/floor:0.0/darkEval:true)`, `executionMode=MARKET`,
  `tradingMode=PAPER, bybitMode=DEMO` — everything else unchanged.
- Providers still listed on `Analysis cycle worker started` (constructed-but-blocked is correct).
- One `Daily AI spend cap exceeded` per completed cycle; ZERO `All providers failed`.

Heartbeat SQL (first full cycle):

```sql
SELECT "timestamp", cycle_id, attrs->>'providerSuccesses' AS provider_successes,
       attrs->>'darkEvaluations' AS dark_evaluations
FROM telemetry_events
WHERE event_type='CYCLE_COMPLETED' AND "timestamp" >= '<CAP_BOOT_UTC>'
ORDER BY "timestamp";
-- expect per valid cycle: providerSuccesses=0, darkEvaluations=2
```

Known band SQL (N completed cycles ⇒ ≈N each of the first three; 0 deactivations):

```sql
SELECT event_type, severity, count(*) AS n, max("timestamp") AS latest
FROM telemetry_events
WHERE "timestamp" >= '<CAP_BOOT_UTC>'
  AND event_type IN ('AI_SPEND_CAP_REACHED','CYCLE_SKIPPED_SPEND_CAP','FALLBACK_ACTIVATED','FALLBACK_DEACTIVATED')
GROUP BY 1,2 ORDER BY 1;
```

Zero-artifacts SQL (ALL must be zero; runoff telemetry `OUTCOME_RECONCILED`/orphan events for
pre-cap positions is EXPECTED and allowed — different event families):

```sql
SELECT
  (SELECT count(*) FROM ai_call_audits WHERE "timestamp" >= '<CAP_BOOT_UTC>') AS ai_calls,
  (SELECT coalesce(sum(cost_usd),0) FROM ai_call_audits WHERE "timestamp" >= '<CAP_BOOT_UTC>') AS ai_spend,
  (SELECT count(*) FROM decisions WHERE "timestamp" >= '<CAP_BOOT_UTC>') AS decisions,
  (SELECT count(*) FROM direction_evaluations WHERE evaluated_at >= '<CAP_BOOT_UTC>' AND NOT dark) AS trading_rows,
  (SELECT count(*) FROM telemetry_events WHERE "timestamp" >= '<CAP_BOOT_UTC>'
     AND event_type IN ('TRADE_EXECUTED','TRADE_REJECTED')) AS trade_events;
```

**B2 COHORT ANCHOR (record in the activation addendum — this pins the registered cohort):**

```sql
SELECT cycle_id, min(evaluated_at) AS first_row, max(evaluated_at) AS last_row,
       count(*) FILTER (WHERE dark) AS dark_rows, count(*) FILTER (WHERE NOT dark) AS trading_rows,
       array_agg(symbol ORDER BY symbol) FILTER (WHERE dark) AS dark_symbols
FROM direction_evaluations
WHERE evaluated_at >= '<CAP_BOOT_UTC>'
GROUP BY cycle_id ORDER BY first_row LIMIT 3;
-- first VALID cycle = dark_rows=2, trading_rows=0, {BTCUSDT,ETHUSDT}
-- record: cap-0 boot epoch-ms (= --park-activated-at) + that cycle id + its first dark row time
```

Health: `/workerz` 200, `/healthz` 200, **`/readyz` 503 containing AI_PROVIDERS_UNAVAILABLE =
EXPECTED parked state** (Docker health uses `/workerz` — container stays green). Open positions are
NOT auto-closed: frozen SL/TP + reconciliation run them off; the book is not "flat" until exchange
occupancy is zero (manual close = separate operator decision).

## PARK-2: `MARKETDUMP_SANTIMENT_ENABLED=false` (restart-only env change)

Boot greps: `santiment=enabled:false` in the AppConfig line; `Starting pipeline with 1 collector(s)`;
`Collector BYBIT started`; ZERO `Santiment collector started` / `Starting poller for frequency`.

Count-delta verification (baseline AFTER the disabled container boots and its persistence queue
drains — a shutdown flush would false-fail a pre-boot baseline; deltas, not timestamps — the table
records source event time, not ingestion time):

```sql
SELECT source, count(*) AS rows, max("timestamp") AS latest FROM market_events GROUP BY source ORDER BY source;
-- repeat ≥65 min later (one former minimum polling interval):
--   BYBIT grows materially; SANTIMENT count EXACTLY unchanged
SELECT event_type, count(*) FROM telemetry_events
WHERE "timestamp" >= '<SANTIMENT_OFF_BOOT_UTC>' AND event_type LIKE 'SANTIMENT_%' GROUP BY 1;
-- expect zero rows
```

`/status`: `santimentEnabled:false`, `santimentQuota:null`. Dark heartbeat still `darkEvaluations=2`.

## PARK-3: credentials (operator; AFTER PARK-1 and PARK-2 verified)

1. Revoke all 3 AI provider keys (vendor consoles). 2. Santiment: record the renewal/cancellation
effective date → cancel billing → revoke the key. 3. DELETE the four `*_API_KEY` Coolify entries
(no dummy values — `ApiKeys` placeholder fallback boots clean). **NEVER touch
`BYBIT_DEMO_API_KEY`/`BYBIT_DEMO_SECRET_KEY` — Bybit is the one credential pair with fail-fast boot
validation.** 4. One final restart → repeat the PARK-1 boot greps + heartbeat (providers may still
appear on the worker-start line — DI construction is expected; zero audit rows; dark 2/cycle).
CONSEQUENCE: the park is now code-revertible but not one-click — reprovision keys before any un-park.

## Post-push re-verification (the single push → one Coolify rebuild; new container boots PARKED)

Repeat PARK-1 boot greps + heartbeat on the new container (same expectations — cap=0 is env, not
image). BOOT expectations from the historical checklist still apply for the dark fragment
(`darkEval:true`, PAPER+DEMO). Expect the fail-closed spend-cap parser: a malformed cap value now
CRASH-LOOPS boot instead of silently restoring $30 — if the container crash-loops after an env edit,
check the cap value FIRST.

## Standing park bands (do-not-chase)

~12/day each of spend-cap + skip + fallback-activation events; `/readyz` 503; PositionReconciler DNS
WARN band (~1–4/day); zero-equity singles (re-open only >1/wk or clustering); dark accrual ~23–24
rows/day continuing; `WORKER_STALE_FATAL` self-heal watch (investigate only if the recurrence gap
shrinks below ~2wk).
