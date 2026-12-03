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

- **Application:** `marketdump` stopped at 14:45Z. The Coolify resource and its volumes were deleted on 2026-12-03 (ledger: PROJECT CLOSE ADDENDUM 4). Auto-deploy on push to `main` was turned off at 14:47Z; the audit log records the change, but the API cannot read the value back.
- **Database:** `marketdump-db` and its 28 GB volume were deleted at 15:12Z.
- **Backups:** every file in the database's backup folder was deleted. Two full dumps (2026-11-03, and one taken today) were read back completely before deletion, but never restored into a database. They now sit only in the operator's macOS Trash.
- **Host:** 36 GB of the 48 GB disk is free. TgSummary still runs there.
- **Credentials, updated 2026-12-03** (ledger: PROJECT CLOSE ADDENDUM 2):
  - the operator reports that the MarketDump API keys are revoked at their providers, including the real (non-demo) Bybit pair and the AI keys; not verified by an agent;
  - the only keys still in use on the host belong to TgSummary;
  - root password SSH is off: the host offers `publickey` only, verified at about 13:15Z.
- **Repository, 2026-12-03:** `turik2304/MarketDump` is public since 13:42Z. It is a new repository that holds only the scrubbed history (ledger: PROJECT CLOSE ADDENDUM 5 and 6).

## Next action

1. Keep `turik2304/MarketDump-old` private. It holds the old history, with the host IP address, the Coolify IDs and the old author email. Its Coolify deploy key and webhook are still attached and can be removed.

## Hard rails

Paper only (`BYBIT_MODE=DEMO`). No PR or preview deploys. Auto-deploy is off since 2026-11-27, but treat a push to `origin/main` as a production deploy anyway: turning auto-deploy back on restores that. Never loosen a guardrail. Ask before real-money, destructive or live-promotion actions. `scripts/db-query.sh` has no database to reach: production Postgres was deleted on 2026-11-27. Gate B2 is terminal: no rerun and no tuning of that cohort. No result-bearing run of any kind without a new ledger registration.
