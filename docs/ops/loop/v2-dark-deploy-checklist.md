# v2 dark-deploy verification checklist (`b1908c3`)

**Why this file exists:** the v2 dark lane writes **ZERO telemetry** (no new EventType). Every dark-lane failure mode is either a container-log WARN or fully silent — **the standing telemetry-only sweep cannot see any of it**. Verifying the deploy (and the ~2-week Gate-B accrual) REQUIRES container-log greps + `bash scripts/db-query.sh` SQL below. Produced by the 2026-07-11 pre-push multi-agent review (5 dimensions + adversarial verification; 8 findings, all P2/NOTE — full detail in the session record; ledger §"Loop 37").

**The three checks that matter most:**
1. **Boot line** — the ONLY signal for a silently disabled dark lane (`darkEval:true` must appear; a stray `MARKETDUMP_DARK_TREND_EVALUATION_ENABLED=false` in Coolify boots clean and accrues nothing).
2. **Dark reason distribution (day-1)** — the ONLY check that catches a dead kline path: fetch failures still produce ~24 healthy-LOOKING rows/day with `reason='insufficient_kline_history'`. At deploy defaults (floor=0.0, FOUR_HOUR) below_slope_floor/daily_disagreement are unreachable and exact_flat is measure-zero, so **any** dark reason row ≈ a Bybit kline fault. Row counts alone lie.
3. **Slope sign/magnitude validation (week-1)** — a units/ordering bug would poison the whole accrual undetectably otherwise.

**Known benign artifacts (pre-identified, do NOT treat as incidents):**
- `CYCLE_SKIPPED_SPEND_CAP` message text now ends `"(dark evaluation lane still runs)"`.
- ~~Spend-cap duplicate FALLBACK_ACTIVATED + false "All providers failed" ERROR~~ — FIXED by the
  Gate A/B increment (recovery branch guarded by `!spendCapBlocked`; capped cycles restored to the
  v1 telemetry footprint). Applies from that increment's deploy onward.

**Dark-lane heartbeat (from the Gate A/B increment's deploy):** `CYCLE_COMPLETED` carries a
`darkEvaluations` attr = successful dark journal saves that cycle (healthy = one per analyzed
symbol; 0 = the accrual is stalled). The telemetry-only sweep can now catch a dead lane:
```
bash scripts/db-query.sh "SELECT date_trunc('day', timestamp) AS d, count(*) AS cycles, sum((attrs->>'darkEvaluations')::int) AS dark_saves, count(*) FILTER (WHERE (attrs->>'darkEvaluations')::int = 0) AS zero_cycles FROM telemetry_events WHERE event_type='CYCLE_COMPLETED' AND attrs ? 'darkEvaluations' GROUP BY 1 ORDER BY 1;"
```
Expected: dark_saves ≈ 2 × cycles, zero_cycles = 0. (Pre-increment rows lack the attr — filtered by `attrs ? 'darkEvaluations'`.)

**ROLLBACK RAIL (from the review — record-keeping until it enters current.md at flip time):** Exposed 1.0.0 `createMissingTablesAndColumns` DOES emit `SET NOT NULL` for nullable-in-DB/non-null-in-code columns (the DatabaseFactory comment saying otherwise is wrong). Consequence: **after Flip 1 writes even ONE null-confidence non_actions row, redeploying any pre-`b1908c3` image crash-loops at boot** (`column "signal_confidence" contains null values`). Pre-flip image rollbacks are safe (committee rows are never null; the old image silently re-tightens and the next v2 deploy re-drops). **Revert lever = env vars, never an image rollback across the v2 migration boundary.**

Container-name helper for the ssh greps: `ssh root@<HOST_IP> "docker ps --format '{{.Names}}'"` and substitute into `<app-container>`.

---

## BOOT (within ~30 min of deploy)

### BOOT-1: Boot config line shows the v2 fragment at exact ship-dark defaults (this is the ONLY signal for a silently disabled dark lane)

```
ssh root@<HOST_IP> "docker logs --since 30m \$(docker ps -qf name=<app-container> | head -1) 2>&1" | grep -m1 'AppConfig resolved' — inspect for the exact fragment: directionSource=COMMITTEE(variant:FOUR_HOUR/floor:0.0/darkEval:true), executionMode=MARKET,  — and confirm tradingMode=PAPER, bybitMode=DEMO on the same line
```

**Expected:** Fragment present verbatim; darkEval:true; directionSource=COMMITTEE; executionMode=MARKET

**If it fails:** darkEval:false → dark lane is OFF with no other signal anywhere — every day until fixed extends the 2-week Gate-B window (fix Coolify env, redeploy). directionSource=TREND or executionMode!=MARKET → LIVE BEHAVIOR IS NOT v1 — revert the env var immediately (P0).

### BOOT-2: No config-parse warnings or boot-fail for the 5 new fields; committee worker-start line unchanged

```
ssh root@<HOST_IP> "docker logs --since 30m \$(docker ps -qf name=<app-container> | head -1) 2>&1" | grep -E "Invalid config: MARKETDUMP_(DIRECTION_SOURCE|EXECUTION_MODE)|directionSource: unknown enum|trendVariant: |trendMinAbsSlopePct: |darkTrendEvaluationEnabled: |executionMode: unknown enum|AI providers are OFF the trade path"
```

**Expected:** Zero matches; separately confirm 'Analysis cycle worker started (interval: 120min, providers: [...])' IS present (providers listed = committee on the trade path; prod cycleMin=120 — the ~121m observed start-to-start cadence is interval-from-completion + cycle duration) and 'Database initialized — tables created' is present

**If it fails:** 'Invalid config' = boot-fail restart loop (env points a non-default mode outside PAPER+DEMO). A malformed-value WARN = env typo (fell back to a default — verify which). 'AI providers are OFF the trade path' = trend mode active = live behavior differs from v1 (P0 revert).

### BOOT-3: Migration actually applied: direction_evaluations exists (16 cols, evidence=jsonb, dark=boolean), non_actions has the 4 new nullable columns AND signal_confidence flipped to nullable

```
bash scripts/db-query.sh "SELECT table_name, column_name, data_type, is_nullable FROM information_schema.columns WHERE (table_name='non_actions' AND column_name IN ('signal_confidence','cycle_id','direction_source','execution_mode','direction_strength')) OR table_name='direction_evaluations' ORDER BY table_name, ordinal_position;"
```

**Expected:** non_actions.signal_confidence is_nullable=YES; non_actions cycle_id/direction_source/execution_mode/direction_strength present (all YES); direction_evaluations rows: id,cycle_id,symbol,evaluated_at,direction_source,execution_mode,resolved_direction,considered_direction,score,signal_price,signal_price_observed_at,variant,reason,evidence(jsonb),feature_as_of,dark(boolean)

**If it fails:** Missing table/columns = every journal insert will fail as a per-symbol container WARN with zero telemetry (accrual dead); signal_confidence still NOT NULL = a latent insert crash for any future null-confidence row. DDL is silent in logs (Exposed logs at DEBUG only) — this SQL is the only positive confirmation.

### BOOT-4: Migration did not touch legacy rows

```
bash scripts/db-query.sh "SELECT count(*) AS backfilled FROM non_actions WHERE timestamp < '<DEPLOY_TS>' AND (cycle_id IS NOT NULL OR direction_source IS NOT NULL OR execution_mode IS NOT NULL OR direction_strength IS NOT NULL);"  (substitute the deploy UTC timestamp)
```

**Expected:** backfilled = 0 (historical rows keep NULL stamps = committee/market by contract)

**If it fails:** Nonzero = something wrote to historical rows — data-provenance corruption for the replay fixture's cohort split; investigate before trusting any cohort segmentation.

## FIRST CYCLES (~2–4h, after 1–2 completed cycles)

### FIRST-CYCLES-1: Dark rows landing with the exact deploy-default signature after the first 1-2 cycles (~2-4h; cadence is ~121min)

```
bash scripts/db-query.sh "SELECT dark, direction_source, symbol, resolved_direction, reason, variant, execution_mode, round(score::numeric,5) AS score, signal_price, evidence, evaluated_at, feature_as_of FROM direction_evaluations ORDER BY evaluated_at DESC LIMIT 12;"
```

**Expected:** Per completed cycle: exactly 2 rows dark=t/direction_source=TREND/variant=FOUR_HOUR/execution_mode=MARKET (one per symbol), resolved_direction LONG|SHORT with reason NULL and evidence containing slope4hPct+slopeFloorPct; plus up to 2 rows dark=f/direction_source=COMMITTEE. signal_price non-null on all.

**If it fails:** Zero rows after 2 CYCLE_COMPLETED telemetry events = journal dead (check WARN grep next; if no WARNs either → env darkEval:false or DI null — both silent). TREND rows with dark=f, or COMMITTEE rows with dark=t = lane-labeling bug → Gate-B population contaminated, stop and fix before accrual counts.

### FIRST-CYCLES-2: No dark-lane/journal WARNs in container logs (these NEVER reach telemetry)

```
ssh root@<HOST_IP> "docker logs --since 5h \$(docker ps -qf name=<app-container> | head -1) 2>&1" | grep -E "Dark trend evaluation failed|Failed to journal trading direction evaluation|Trend kline fetch failed|Pre-gate trend resolve failed|Failed to persist non-action"
```

**Expected:** Zero matches. ('Pre-gate trend resolve failed' is structurally impossible at COMMITTEE defaults — any occurrence means the direction source is not COMMITTEE.)

**If it fails:** 'Dark trend evaluation failed' every cycle = repo.save/insert failure (schema/permissions) → zero-or-partial accrual; 'Trend kline fetch failed' = Bybit kline path down → rows exist but are all reason-rows (see day-1 reason check); 'Pre-gate trend resolve failed' = P0 config drift to TREND mode.

### FIRST-CYCLES-3: Timing-honesty invariants hold on every row (Gate-B data integrity)

```
bash scripts/db-query.sh "SELECT count(*) FILTER (WHERE feature_as_of > evaluated_at) AS bad_feature_order, count(*) FILTER (WHERE signal_price_observed_at > evaluated_at) AS bad_tick_order, count(*) FILTER (WHERE dark AND reason IS NULL AND (evidence->>'slope4hPct') IS NULL) AS directional_missing_slope, round(max(EXTRACT(EPOCH FROM (evaluated_at - feature_as_of))) FILTER (WHERE dark)) AS max_resolve_secs FROM direction_evaluations;"
```

**Expected:** bad_feature_order=0, bad_tick_order=0, directional_missing_slope=0, max_resolve_secs < ~30 (bounded by the 60s Bybit HTTP timeout)

**If it fails:** Any ordering violation = the lookahead-safety stamps are dishonest — the accrued population is unusable for offline replay (the core Gate-B property); large max_resolve_secs = kline fetch degrading cycle latency.

### FIRST-CYCLES-4: Cycle duration and committee behavior unchanged (dark lane adds only ~1-2s of kline fetch)

```
bash scripts/db-query.sh "SELECT date_trunc('day', timestamp) AS d, count(*) AS cycles, round(avg((attrs->>'durationMs')::bigint)/1000.0,1) AS avg_cycle_s FROM telemetry_events WHERE event_type='CYCLE_COMPLETED' AND timestamp > now() - interval '7 days' GROUP BY 1 ORDER BY 1;"
```

**Expected:** Post-deploy avg_cycle_s within ~+10s of the pre-deploy days; cycles/day ≈ 12 unchanged

**If it fails:** A jump of minutes = the pre-gate kline fetch is stalling cycles (network) — trade timing drifts from v1 cadence; investigate Bybit connectivity/timeouts.

## DAY 1

### DAY-1-1: Row rates: dark = 2 x completed cycles (~23-24/day), trading lane close behind, no duplicates

```
bash scripts/db-query.sh "SELECT (SELECT count(*) FROM telemetry_events WHERE event_type='CYCLE_COMPLETED' AND timestamp > now() - interval '24 hours') AS cycles, count(*) FILTER (WHERE dark) AS dark_rows, count(*) FILTER (WHERE NOT dark) AS trading_rows, (SELECT count(*) FROM (SELECT cycle_id, symbol, dark FROM direction_evaluations GROUP BY 1,2,3 HAVING count(*)>1) x) AS dups FROM direction_evaluations WHERE evaluated_at > now() - interval '24 hours';"
```

**Expected:** dark_rows = 2 x cycles (exact, +/-1 only if a cycle hard-failed mid-loop — cross-check an 'Analysis cycle failed' ERROR); trading_rows >= ~0.85 x dark_rows (gaps only from cooldown/spend-cap/no-data/all-providers-fail cycles); dups=0

**If it fails:** dark_rows < 2x cycles = per-symbol journal failures (grep WARNs); trading_rows collapse with healthy dark = provider outage or spend-cap day (verify CYCLE_SKIPPED_SPEND_CAP / PROVIDER_FAILED — expected behavior, dark continues by design); dups>0 = double journaling → biased Gate-B stats.

### DAY-1-2: Dark reason distribution is ~100% directional at deploy defaults (the ONLY check that catches a dead kline path, since row counts stay healthy)

```
bash scripts/db-query.sh "SELECT dark, coalesce(reason,'<directional>') AS reason, count(*) FROM direction_evaluations WHERE evaluated_at > now() - interval '24 hours' GROUP BY 1,2 ORDER BY 1,3 DESC;"
```

**Expected:** dark=t rows: ~100% '<directional>'. With floor=0.0 and variant=FOUR_HOUR, below_slope_floor and daily_disagreement are UNREACHABLE and exact_flat is measure-zero — so any dark 'insufficient_kline_history' = Bybit kline fetch/confirmation fault. dark=f rows: the familiar committee mix (confidence/consensus-below-minimum, ReversalGuard skip reasons, blocked_by_fallback:*, occasional NULL=Trade).

**If it fails:** Dark reason rows >0: kline path broken (WARN variant) or all-candles-unconfirmed (SILENT variant — no WARN exists for it); either way those rows carry no direction → accrual clock is effectively paused even though counts look fine.

### DAY-1-3: signal_price completeness + slope magnitude plausibility

```
bash scripts/db-query.sh "SELECT count(*) AS n, count(signal_price) AS with_price, count(signal_price_observed_at) AS with_price_ts, count(*) FILTER (WHERE dark AND abs((evidence->>'slope4hPct')::float) > 5) AS implausible_slopes FROM direction_evaluations WHERE evaluated_at > now() - interval '24 hours';"
```

**Expected:** with_price = with_price_ts = n; implausible_slopes = 0 (BTC/ETH 4h least-squares slope is typically 0.005-0.5 %/candle; >5 %/candle means a units/normalization bug)

**If it fails:** NULL prices with healthy directions = market-data feed outage (finding 3): rows unusable for entry-priced replay AND the trading lane is silently paused (its skip logs at DEBUG only); implausible slopes = evidence payload wrong → Gate-B sweep would tune thresholds on garbage.

### DAY-1-4: New non_actions rows carry the v2 stamps; stamps join back to the journal

```
bash scripts/db-query.sh "SELECT count(*) AS new_rows, count(cycle_id) AS with_cycle, count(*) FILTER (WHERE direction_source='COMMITTEE') AS committee, count(*) FILTER (WHERE execution_mode='MARKET') AS market, count(signal_confidence) AS with_conf, count(*) FILTER (WHERE cycle_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$') AS uuid_format, count(*) FILTER (WHERE EXISTS (SELECT 1 FROM direction_evaluations de WHERE de.cycle_id = non_actions.cycle_id AND de.symbol = non_actions.symbol)) AS joins_to_journal FROM non_actions WHERE timestamp > now() - interval '24 hours';"
```

**Expected:** with_cycle = committee = market = with_conf = uuid_format = joins_to_journal = new_rows (committee rejections keep non-null signal_confidence; every stamped cycle_id resolves to journal rows)

**If it fails:** NULL stamps on new rows = the exact-cycle reconciliation for v2 replay silently degrades back to the ±10m heuristic; with_conf < new_rows at committee defaults = confidence pipeline regression; joins_to_journal shortfall = cycle_id mismatch between worker paths.

### DAY-1-5: AI provider behavior and spend UNCHANGED (committee unaffected by the dark lane)

```
bash scripts/db-query.sh "SELECT date_trunc('day', timestamp) AS d, count(*) AS calls, count(DISTINCT cycle_id) AS cycles, round((count(*)::numeric/NULLIF(count(DISTINCT cycle_id),0)),1) AS calls_per_cycle, round(sum(cost_usd)::numeric,4) AS usd FROM ai_call_audits WHERE timestamp > now() - interval '4 days' GROUP BY 1 ORDER BY 1;"
```

**Expected:** Post-deploy day: calls_per_cycle and usd/day within normal variance of the 3 prior days (historically 3 providers x 2 symbols = ~6 calls/cycle); count of analysis_results rows per cycle also unchanged if spot-checked

**If it fails:** Calls drop to 0 with cycles running = providers off the trade path = TREND mode active (P0: live behavior differs from v1); calls double = duplicate fan-out regression; cost spike = prompt-size regression — all would contradict the ships-dark guarantee.

### DAY-1-6: No NEW ERROR-severity telemetry or unexplained container ERRORs

```
bash scripts/db-query.sh "SELECT event_type, count(*) FROM telemetry_events WHERE timestamp > now() - interval '24 hours' AND severity='ERROR' GROUP BY 1 ORDER BY 2 DESC;" ; then ssh root@<HOST_IP> "docker logs --since 24h \$(docker ps -qf name=<app-container> | head -1) 2>&1" | grep ' ERROR ' | grep -vE 'UnresolvedAddressException|PROVIDER_FAILED|spend cap'
```

**Expected:** Only historically-known ERROR event types (e.g. AI_SPEND_CAP_REACHED/CYCLE_SKIPPED_SPEND_CAP on cap days); container ERROR grep returns nothing new beyond the known PositionReconciler DNS noise; note the CYCLE_SKIPPED_SPEND_CAP message now ends '(dark evaluation lane still runs)' — update any alert matching the old exact string

**If it fails:** A new ERROR type or repeated 'Analysis cycle failed' = the cycle envelope is breaking — dark accrual gaps will follow; silent-to-telemetry failures still require the container grep half of this check.

### DAY-1-7: If any trade/reversal happened: decisions payload stamped

```
bash scripts/db-query.sh "SELECT id, decision_type, payload->>'directionSource' AS ds, payload->>'executionMode' AS em, source_cycle_id FROM decisions WHERE timestamp > now() - interval '24 hours' ORDER BY timestamp DESC LIMIT 10;"
```

**Expected:** Zero rows is fine (quiet day). Any new row: ds='COMMITTEE', em='MARKET'; reversal closes additionally have source_cycle_id populated (indexed column matches payload)

**If it fails:** NULL stamps on new decisions = cohort segmentation for replay silently loses the committee/market labels; mismatched source_cycle_id = exact journal joins for reversal closes broken.

## WEEK 1 (repeat weekly through the ~2-week accrual window)

### WEEK-1-1: Accrual on track + zero-gap days (run this weekly for the whole ~2-week window — the telemetry-only sweep CANNOT see any of it)

```
bash scripts/db-query.sh "SELECT date_trunc('day', evaluated_at) AS d, count(*) FILTER (WHERE dark) AS dark_rows, count(*) FILTER (WHERE dark AND reason IS NOT NULL) AS dark_reason_rows, count(*) FILTER (WHERE dark AND signal_price IS NULL) AS dark_priceless, count(*) FILTER (WHERE NOT dark) AS trading_rows FROM direction_evaluations GROUP BY 1 ORDER BY 1;"
```

**Expected:** Every day: dark_rows 22-24, dark_reason_rows ~0, dark_priceless 0; week total ≈ 165-170 dark rows; 2-week Gate-B target ≈ 330

**If it fails:** A day <20 = outage/worker wedge (correlate with /workerz + CYCLE_COMPLETED); reason_rows or priceless creeping up = findings 2/3 in progress — the accrual window is silently degrading and Gate B's earliest start date slips one-for-one with bad days.

### WEEK-1-2: SIGN/ORDERING validation: slope4hPct sign agrees with the realized 56h price move (14 x 4h regression window), plus one manual chart cross-check

```
bash scripts/db-query.sh "WITH d AS (SELECT id, symbol, evaluated_at, feature_as_of, (evidence->>'slope4hPct')::float AS slope, signal_price FROM direction_evaluations WHERE dark AND (evidence->>'slope4hPct') IS NOT NULL AND signal_price IS NOT NULL), j AS (SELECT d.*, (SELECT (m.payload->>'price')::float FROM market_events m WHERE m.symbol=d.symbol AND m.event_type='PRICE_UPDATE' AND m.timestamp <= d.feature_as_of - interval '56 hours' ORDER BY m.timestamp DESC LIMIT 1) AS price_56h_ago FROM d) SELECT symbol, count(*) AS n, round(avg(CASE WHEN sign(slope)=sign(signal_price-price_56h_ago) THEN 1.0 ELSE 0.0 END)::numeric,2) AS sign_agreement FROM j WHERE price_56h_ago IS NOT NULL GROUP BY 1;"  MANUAL CROSS-CHECK: take the newest dark BTCUSDT row (SELECT evaluated_at, feature_as_of, resolved_direction, evidence FROM direction_evaluations WHERE dark AND symbol='BTCUSDT' ORDER BY evaluated_at DESC LIMIT 1;) and on a public BTCUSDT 4h chart (Bybit/TradingView) read the 14 fully-closed candles ending at the last 4h boundary >=60s before feature_as_of: if price visibly rose across those 56h the row must say resolved_direction=LONG with slope4hPct>0, and |slope4hPct| should be roughly (total % move over the window)/14 within a small factor (least-squares vs endpoint).
```

**Expected:** sign_agreement >= ~0.70 per symbol once n >= ~30 (least-squares slope and 56h endpoint move mostly agree; V-shaped chop causes legitimate disagreements). Manual check: sign matches the visible trend, magnitude in the 0.01-0.5 %/candle band.

**If it fails:** sign_agreement ≈ 0.0 = INVERTED slope (ordering/sign bug — the whole accrued population is anti-signal and the trend-sweep would 'validate' the exact wrong rule); ≈ 0.5 = slope is noise (window/confirmation bug). Either verdict = discard accrued rows, fix, restart the window — this is the one bug that dishonestly poisons Gate B while passing every count check.

### WEEK-1-3: Calibration cohort guard: trendOutcomesSkipped stays 0 at committee defaults

```
bash scripts/db-query.sh "SELECT timestamp, attrs->>'trendOutcomesSkipped' AS trend_skipped, attrs->>'outcomes' AS outcomes FROM telemetry_events WHERE event_type='CALIBRATION_SNAPSHOT_WRITTEN' ORDER BY timestamp DESC LIMIT 4;"
```

**Expected:** trend_skipped='0' on every snapshot (no TREND-stamped decisions can exist while directionSource=COMMITTEE)

**If it fails:** Nonzero = a decision stamped directionSource=TREND actually traded = the ships-dark guarantee was violated at some point (P0 config drift) — audit decisions.payload->>'directionSource' history immediately.


---
_Generated from the pre-push review workflow (session e4632e77, run wf_f9fe3bc8); SQL identifiers verified against the repo (scripts/db-query.sh host, cost_usd, durationMs, attrs jsonb)._
