# Gate B2 — terminal one-shot runbook (registered 2026-07-28, Loop 38)

**Purpose:** run day is zero-thinking. Everything result-bearing was registered in ledger §"Loop 38 —
COST TEARDOWN → FLAT-PARK + Gate B2 REGISTRATION" and hardcoded in `TrendReplicationRunner`
(arm `daily_agreement_f0.05`, 48h horizon, 560-row/280-cycle fresh cohort, July prior bounds, the
full clause package). The CLI supplies only provenance identifiers, validated against the constants.

**This is a NEW confirmatory gate on untouched data.** Gate B1's sealed FAIL stays frozen. An
August pass cannot erase July — the pooled veto is part of the bar.

## When to run (both must hold)

1. **Cohort complete:** 560 dark rows accrued after the verified cap-0 boot instant (the anchor in
   the activation addendum). At ~23.4 rows/day ≈ 24 days ⇒ ≈ Aug 21–25 (an alarm, NOT a stopping rule).
2. **Mature:** ≥48h + one closed 5m path candle after the 560th row's `evaluated_at`.

Running early is safe-by-construction: the tool fails closed pre-economics ("fresh cohort
incomplete" / "immature_horizon") and renders NO metrics. Do not probe it for fun — one
result-bearing run is the registration.

## Before the run

1. Fresh read-only fixture export: `scripts/export-decision-replay-fixture.sh` → record counts + sha256.
2. Confirm the accrual counts with the flat-park checklist SQL (integrity only — NO outcome looks).
3. The registered prediction is already ledgered (Loop 38 entry, `loop38-b2` tag). No new prediction
   is needed — the tool REFUSES a prediction without the tag.

## The run (all local; DEMO-pinned; no prod deploy)

```
./gradlew :app:decisionReplay --args='--mode=trend-replication --prediction="loop38-b2: lean FAIL — the arm passes only if a genuine trend regime arrives in the fresh window; pooled must first repay July'\''s −9.56R; P(PASS)≈0.2; arm/bars frozen, one look." --profile=/Users/artursibagatullin/AndroidStudioProjects/MarketDump/docs/ops/loop/profiles/prod-2026-07-dark-cohort.profile --park-activated-at=<CAP0_BOOT_EPOCH_MS from the activation addendum> --cohort-from=<FIRST selected fresh row epoch-ms> --cohort-through=<LAST (560th) selected fresh row epoch-ms> --prior-cohort-from=1783765243000 --prior-cohort-through=1784974843000'
```

- The profile is the SAME 19-key deployment profile (cap/Santiment are not simulator inputs).
- `--cohort-from/--cohort-through` must EQUAL the first/last of the deterministic selection (query
  them with the checklist's anchor SQL); they are provenance echoes, not selection inputs.
- The CLI is SEALED: any extra/duplicate argument (`--horizon-hours`, `--cutoff`, `--trend-*`,
  `--seed`, `--floors-sensitivity`, …) errors out.
- Absolute `--profile` path (the Gradle task's working dir is `app/`).

## Outcomes (pre-committed — no discretion on run day)

- **`GATE_B2_FAIL`** (any economic clause): terminal. Remain FLAT; no second look on this cohort;
  ledger the result citing the Loop 38 registration; a different strategy family = a new loop on
  untouched data.
- **`TERMINAL RUN INVALID`** (population/maturity/mixed-key/parity/artifact): NOT an economic fail —
  nothing was exposed. Fix the stated integrity cause; a contaminated cohort requires a NEW untouched
  560-row block (new anchor, addendum-recorded).
- **`GATE_B2_PASS_PENDING_GATE_A`**: freeze the arm; Gate A maker-fill on it (registered `cfebedd`
  bars: ≥20 fills, netR>0, PF≥1.3, paired Δ≥0, fill-gap ≤10.0pp, DD ≤+1.5R, TP-taker sensitivity)
  with a NEW prediction commit BEFORE that run. PASS+PASS ⇒ propose **Flip 1** to the operator
  (`MARKETDUMP_DIRECTION_SOURCE=trend`, single env var; TREND ignores the AI cap — $0 AI engine).
  NOTE: keys were revoked at park — un-parking anything requires reprovisioning first.

## Artifacts

The terminal report self-writes to `app/build/decision-replay/report-trend-replication-<through>.md`
(refuses overwrite; full 64-char hashes + full git SHA in provenance). Archive it + ledger the
result entry citing: fixture sha256, report sha256, git SHA, and the Loop 38 registration section.

## Known noise (do not chase on run day)

Park bands per `flat-park-deploy-checklist.md` (spend-cap/fallback per cycle, `/readyz` 503,
PositionReconciler DNS band, zero-equity singles ≤1/wk, `WORKER_STALE_FATAL` gap-watch).
