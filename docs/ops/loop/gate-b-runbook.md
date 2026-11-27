# Gate B → Gate A run day — execute-only runbook (prepared 2026-07-24)

**Purpose:** 2026-07-27 becomes a zero-thinking day. Everything decidable was decided and verified on
07-24 (ledger §"WEEK-1 sweep (run late, 07-24)"). Only execution + predictions remain.

**Why the run cannot happen earlier (registered, not bureaucratic):** ledger §"Gate A/B tooling
SHIPPED" item (c) pre-registers *cohort maturity ~07-27 = 07-25 cohort + 48h*. The youngest cohort
rows need their full 48h forward-outcome window of market data — that data does not exist before
~2026-07-27T10:20Z. Running earlier means a smaller-N cohort + optional-stopping risk (and an early
run was already refused once, 07-13 — ledger §"Gate-A threshold REGISTRATION").

## Sealed cohort (pre-declared here; no discretion on run day)

- `--cohort-from=1783765243000` (2026-07-11T10:20:43Z — the `324da44` dark deploy)
- `--cohort-through=1784974843000` (2026-07-25T10:20:43Z — deploy + exactly 14 days)
- Expected N ≈ 328±4 dark rows (measured pace 23.4/day; 304 @ 07-24 07:42Z). Known missingness:
  2 zero-equity-skipped cycles (07-12, 07-21) = 4 dark rows, exogenous (Bybit REST blips), ≈1.2%.
- **Earliest honest run: 2026-07-27T10:20:43Z** (last cohort row + 48h horizon).

## Sequence (all local — the gates need NO prod deploy)

0. **Post-seal push (any time after 07-25 10:20:43Z, decoupled from the gates):** push the banked
   local commits (`abca895..HEAD`). Held pre-seal deliberately — a push triggers a Coolify
   rebuild+redeploy and would put a third image into the cohort's final day (profile re-verification
   burden for zero benefit). After deploy: checklist BOOT-1/BOOT-2; expect the NEW
   `POSITION_RECONCILIATION_FAILED` WARN band (~1–4/day DNS) in telemetry from then on (05af066).
1. **Final accrual check:** re-run checklist WEEK-1-1 SQL for the sealed window; confirm final N,
   `dark_reason_rows` ≤ ~1 (the known 07-19 ETH row), `dark_priceless` = 0.
2. **Predictions FIRST (registered: values at run time, committed BEFORE any result-bearing run).**
   Ledger a short entry filling this template, then commit it:
   - P1: does ANY deployable arm (chrono rails + floor/1d-agreement) clear COMMITTEE_OBSERVED on
     H1-frozen selection + H2/full-window confirm? (prior: genuine hurdle; honest FAIL is a live outcome)
   - P2: winner guess (variant × floor) + expected sign/rough magnitude of Δ vs COMMITTEE_OBSERVED.
   - P3: twins-on-taken Δ(A−B1) stays ≈0 (the $0/day argument).
   - P4 (Gate A): predicted fill-gap (bar: ≤10.0pp) + DD-regression (bar: ≤1.5R).
3. **Export fixture:** `scripts/export-decision-replay-fixture.sh` — record the echoed counts
   (expect ~2× N direction_evaluations, half dark) + `shasum -a 256` of the fixture into the ledger.
4. **Gate B:**
   ```
   ./gradlew :app:decisionReplay --args='--mode=trend-sweep --prediction="<P1/P2 one-liner>" --profile=docs/ops/loop/profiles/prod-2026-07-dark-cohort.profile --cohort-from=1783765243000 --cohort-through=1784974843000'
   ```
   Primary floor grid is PINNED {0, 0.05, 0.1}; selection is H1-frozen with H2 + full-window
   confirming the single winner vs BOTH baselines → `GATE_B_PASS_PENDING_GATE_A` or FAIL.
5. **Gate A (only on Gate B PASS; substitute the frozen variant/floor):**
   ```
   ./gradlew :app:decisionReplay --args='--mode=maker-fill --prediction="<P4 one-liner>" --profile=docs/ops/loop/profiles/prod-2026-07-dark-cohort.profile --cohort-from=1783765243000 --cohort-through=1784974843000 --trend-variant=<FROZEN> --trend-floor=<FROZEN> --tick-sizes=BTCUSDT:0.1,ETHUSDT:0.01 --quote-timeout-seconds=180 --max-requotes=3 --max-chase-bps=25 --max-signal-age-seconds=900'
   ```
   Registered bars (`2e724cc`, pre-result): fill-gap ≤ 10.0pp, DD-regression ≤ 1.5R.
6. **Outcomes (pre-committed):**
   - PASS + PASS → ledger results → propose **Flip 1** to operator (`MARKETDUMP_DIRECTION_SOURCE=trend`,
     single env var, independently revertible; observe ≥1wk + shadow-maker trace per the ladder).
   - ANY FAIL → **NO FLIP** (registered live outcome). Ledger honestly; committee keeps running;
     next lever discussion is a separate loop.

## Known noise on run day (do not chase)

- PositionReconciler container ERRORs (~1–4/day DNS band; telemetry WARN counterpart arrives with the
  post-seal push).
- Zero-equity singles: mechanism CLOSED 07-24 (transient Bybit REST outage → correct fail-closed
  skip). Re-open only on acceleration (>1/wk) or clustering.
- `WORKER_STALE_FATAL` on `market-event-persistence`: 2nd occurrence 07-22 (prev 06-25); watchdog
  self-heal proven (6s restart, 0 rows lost). Investigate only if the gap shrinks below ~2wk.
