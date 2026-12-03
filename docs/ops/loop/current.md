# Current Snapshot (VOLATILE — overwrite each loop)

**As of 2026-11-27: PROJECT CLOSED. The operator applied the ADR-001 stop rule and decided to STOP and ARCHIVE. No strategy runs, none is registered, and the book is FLAT.** Authority: the ledger row "PROJECT CLOSE" (2026-11-27). Research behind it: `docs/ultra/261127-continue-or-pivot/261127-research.md`.

## What was decided

- Stop the current direction, and start no new strategy family under the operator's answers of 2026-11-27 (purpose: make money; real capital under $10,000; AI not required in the decision path).
- Keep the repository and the ledger. The 2026-11-03 dump was meant to be kept as well. The operator reversed that on 2026-11-27: the production database and every backup were deleted, and the last copies sit in the operator's macOS Trash (ledger: PROJECT CLOSE ADDENDUM 1).
- Unchanged: paper only (`bybitMode=DEMO`), AI cap 0, Santiment cancelled, `daily_agreement_f0.05` closed as terminal by Gate B2.
- Reopen only if the operator would put about $50,000 or more behind a strategy that passed, or if learning or a public write-up becomes a goal in its own right. Then only through a registered offline test under a new loop. A candidate test is specified in section 7.3 of the research file; it is not registered and was not run.

## Final record

190 closed outcomes from 2026-06-02 to 2026-07-29: 37.9% win rate, -0.144% a trade, sum -27.45 pp, realised -$1,369.42. Demo equity is not strategy PnL, because it includes the demo wallet's own 1 BTC and 1 ETH (ledger: PROJECT CLOSE, correction 1).

## Production, 2026-11-27 about 15:15Z

Verified by the recovery session through the Coolify API, its audit log and SSH reads of the host (ledger: PROJECT CLOSE ADDENDUM 1):

- **Application:** `marketdump` stopped at 14:45Z. No container exists, and the Coolify resource remains, stopped. Auto-deploy on push to `main` was turned off at 14:47Z; the audit log records the change, but the API cannot read the value back.
- **Database:** `marketdump-db` and its 28 GB volume were deleted at 15:12Z.
- **Backups:** every file in the database's backup folder was deleted. Two full dumps (2026-11-03, and one taken today) were read back completely before deletion, but never restored into a database. They now sit only in the operator's macOS Trash.
- **Host:** 36 GB of the 48 GB disk is free. TgSummary still runs there.
- **Credentials, updated 2026-12-03** (ledger: PROJECT CLOSE ADDENDUM 2):
  - the operator reports that the MarketDump API keys are revoked at their providers, including the real (non-demo) Bybit pair and the AI keys; not verified by an agent;
  - the only keys still in use on the host belong to TgSummary;
  - root password SSH is off: the host offers `publickey` only, verified at about 13:15Z.

## Next action

1. Optional: delete the stopped `marketdump` application in Coolify. A restart would need a new database and would start from empty tables.
2. Before the repository goes public: the host IP address and Coolify IDs are gone from the local history (ledger: PROJECT CLOSE ADDENDUM 3). `origin/main` still holds the old history, and GitHub still serves old commits by hash. Publish through a new repository, or ask GitHub Support to purge the old commits before the visibility changes.

## Hard rails

Paper only (`BYBIT_MODE=DEMO`). No PR or preview deploys. Auto-deploy is off since 2026-11-27, but treat a push to `origin/main` as a production deploy anyway: turning auto-deploy back on restores that. Never loosen a guardrail. Ask before real-money, destructive or live-promotion actions. `scripts/db-query.sh` has no database to reach: production Postgres was deleted on 2026-11-27. Gate B2 is terminal: no rerun and no tuning of that cohort. No result-bearing run of any kind without a new ledger registration.
