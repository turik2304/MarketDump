# Current Snapshot (VOLATILE — overwrite each loop)

**As of 2026-08-26 15:36Z: Loop 38 is terminal — `GATE_B2_FAIL`; remain FLAT.** The registered `daily_agreement_f0.05` trend arm failed the untouched August confirmation and the pooled July+August veto. Per the pre-committed branch: **no second look on this cohort, Gate A is NOT run, no Flip 1, and `MARKETDUMP_DIRECTION_SOURCE` remains `COMMITTEE` behind the cap-0 park.** A future attempt must be a different strategy family under a new loop and untouched data.

## Gate B2 terminal result

- Run: 2026-08-26 15:33–15:35Z, local-only `:app:decisionReplay`; no production mutation.
- Fixture: 190 cases / 889 non-actions / 1,337 candidate points / 1,526 direction evaluations (1,112 dark), sha256 `bc8e77ef3e267576cfd36053359569c80853fa345103beae927cd439c81cda35`.
- Provenance: git `11c251715b1235c52166def8c77884583eaa1765`, DEMO/PAPER, profile sha256 `dfb7c7983605d977`, cohort `1785272520300..1787255345055`.
- Integrity: fresh 560/560 scoreable, 280 complete cycles × 2 symbols, zero duplicates/mixed rows/lookahead/missing prices or scores; live↔replay parity exact (560 slope checks, max drift 0). July prior 330/330 scoreable, parity exact on 329 directional rows; the one registered explained no-read stayed 0R.
- Fresh arm: **14 trades, −0.660R, PF 1.449, 42.9% win, maxDD 5.413R**. First half −1.626R; second half +0.965R. It beat always-trade descriptively (+9.241R full-window; positive delta in both halves) but failed positivity, ≥30 trades, and both paired-bootstrap lower bounds.
- Pooled July+fresh: **31 trades, −10.222R, PF 0.791**, paired LB −0.193 vs flat and −0.018 vs always-trade. The registered robustness veto failed decisively.
- Terminal report (tracked byte-identical archive; sha256 `7f08b1036286b4a48b6c09f7466e9607affb4f1b4c7c73b7cc2422b23ef508e0`): `docs/ops/loop/artifacts/gate-b2-terminal-1787255345055.md`.
- Prediction score: registered lean-FAIL P(PASS)≈0.2 **HELD**; the arm did not establish a genuine profitable trend regime or repay July.

## Production / park

- Coolify MCP is restored and verified from Codex (`@masonator/coolify-mcp` 2.19.4). App `<APP_UUID>` is `running:healthy` on image/commit `11c2517`; latest deploy remains 2026-07-29.
- Safety/config verified from Coolify: production `MARKETDUMP_BYBIT_MODE=DEMO`, AI cap `0`, Santiment `false`. Preview deployments are disabled; never use them because historical preview credentials are real-money-sensitive.
- Park remains exact since 2026-07-28: **0 AI calls, 0 decisions, 0 trading-lane rows, 0 open positions** after the anchor. At the pre-run sweep, 698 dark rows / 349 cycles had accrued; the sealed cohort uses only the first 560.
- Data: Bybit fresh through 2026-08-26 15:16Z; Santiment frozen at 23,495 rows / latest 2026-07-28 21:00Z. Operator confirms the Santiment subscription is cancelled service-side.
- Mandatory log scan: expected cap-0 ERROR/WARN band; transient Bybit REST failures and `10002` clock-skew retries self-recovered via force-resync; one zero-equity cycle skip at 2026-08-26 01:15Z (post-cohort). `WORKER_STALE_FATAL` remains 6 since park, latest 2026-08-20 23:11Z; no newer recurrence.

## Next action

1. **Close PARK-3 credentials:** delete `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GOOGLE_AI_API_KEY`, and `SANTIMENT_API_KEY` from both production and preview Coolify scopes; never touch `BYBIT_DEMO_*` or other Bybit credentials. Provider-side AI revocation status still needs operator confirmation.
2. **Start a new strategy loop or stop unnecessary accrual:** Gate B2 permanently closes this trend arm. Before any new result-bearing evaluation, register a genuinely different family, prediction, OEC bar, and untouched cohort. If no new experiment is chosen, decide whether to stop the parked collector to avoid indefinite DB growth.
3. **Hygiene queue:** investigate intermittent `market-event-persistence` stalls and recurrent Bybit `10002` retries; move dark evaluation before the zero-equity check only in a future registered increment, never retroactively for this sealed cohort.

## Hard rails

Paper only (`BYBIT_MODE=DEMO`); no PR/preview deploys; never loosen a guardrail; ask before real-money/destructive/live-promotion actions; one registered experiment at a time; `scripts/db-query.sh` remains read-only. Gate B2 is terminal: **no rerun and no tuning this cohort.**
