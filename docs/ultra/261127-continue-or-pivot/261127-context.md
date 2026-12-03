# MarketDump: project context for the continue / suspend / pivot decision

Snapshot as of 2026-11-27. Input for the next research round, not a decision. It is point-in-time like the rest of `docs/ultra/`; `docs/ops/loop/ledger.md` stays authoritative for every keep, revert, and reject.

Source tags used below:
- **[DB]** read today from the production database through `scripts/db-query.sh` (read-only).
- **[host]** read today from the production server over SSH or the Coolify API.
- **[ledger:N]** `docs/ops/loop/ledger.md` line N. Other files are named in full.
- **[git]** this repository's history.

## 1. The question

The owner is asking whether the project is worth continuing in its current direction, or whether to suspend it and approach the goal another way. This document gathers the facts that question needs. Section 11 lists the options and the questions the research should answer. Section 12 lists what only the owner can answer.

The project set its own stop rule at the start. ADR-001 (2026-03-27): if the system "fails to beat buy-and-hold BTC after 90 days ... simplify the system or halt development" (`docs/adr/001-system-architecture.md:337-339`). Paper trading started on 2026-06-01, so the 90 days ended around 2026-08-30. No loop document records that check being made.

## 2. Summary

1. MarketDump is a Kotlin/JVM bot that trades BTC and ETH perpetual futures on Bybit's DEMO (paper) account. It runs as a strict experiment loop: one variable per loop, predict before measuring, pre-registered pass bars, and an append-only ledger. No real money was ever traded.
2. Effort: 188 commits from 2026-03-19 to 2026-11-27, made on 37 distinct days. Code: 23,754 lines of main Kotlin and 13,967 lines of tests [git]. About 7,600 main lines are offline evaluation and replay tooling.
3. Live paper record: 190 closed trades from 2026-06-02 to 2026-07-29. Win rate 37.9%, average -0.144% per trade, sum -27.45 percentage points. Demo equity went from 169,407 to 165,221 [DB].
4. Every directional idea was tested against pre-registered bars and none passed:
   - the 3-LLM committee: its direction was about as good as random, and the 3 models agreed so often they acted like one (kappa 0.87-1.00);
   - RAG experience memory;
   - a trend-quality gate (ER/Choppiness);
   - lowering the confidence gate;
   - aggregation upgrades;
   - the v2 mechanical trend engine, which failed Gate B1 and then the terminal Gate B2.
5. The project's own cost diagnosis: about 6.5 bps of gross edge per trade against about 11.7 bps of execution drag plus about 4.6 bps of AI spend [ledger:593]. Costs were roughly 2.5 times the edge.
6. Cash spent that is on record: $478.30 of AI calls logged in the database [DB], plus a Santiment subscription at $249/month (the docs give conflicting prices). No hosting cost is documented.
7. The bot has been parked flat since 2026-07-28: AI spend cap 0, no decisions, no positions. The ledger closed the trend family on 2026-08-26 and requires any future attempt to be a genuinely different strategy family, tested on untouched data under a new loop [ledger:684].
8. After that, the parked collector kept writing raw market ticks with no retention. The server's disk filled around 2026-09-25 and production was down for about two months, with no alert reaching the owner. It was restored on 2026-11-27 and is again close to full: 562 MB free on a 48 GB disk [host].
9. Durable assets: a working ingestion, execution, and reconciliation pipeline with safety rails; a replay and backtest harness; a detailed falsification log; and 41 million raw market events (27 GB in the database, about 0.8 GB as a compressed archive).
10. What was not tried: maker-first (post-only) execution, funding or basis carry, more symbols, longer or shorter timeframes, and any non-directional strategy.

## 3. What the system is

**Goal.** ADR-001 set it out: "mimic a professional crypto investor" using multi-source data, consensus across several LLMs, strict risk rules, and a self-teaching loop. The target budget was about $500-600/month, and live trading would need 30+ days of paper trading first (`docs/adr/001-system-architecture.md:12-30`).

**North Star and success metric.** The North Star is maximum risk-adjusted realized PnL. The success metric is expectancy x frequency - costs. Its proxy is weekly net realized PnL with profit factor >= 1.3 and average win / average loss >= 1.2 (`docs/ops/loop/context.md:14-19`).

**Venue and scope.**
- Bybit v5 linear USDT perpetuals, DEMO endpoint only. `bybitMode=DEMO` is the only real paper gate.
- Two symbols, hardcoded: BTCUSDT and ETHUSDT (`StaticTradingUniverse.kt:13-16`).
- One position per symbol.
- Analysis every 120 minutes in production (code default 240).

**Decision path (v1, as built):**
1. Bybit WebSocket (and Santiment until it was turned off) publish events on an in-process bus. They are persisted to `market_events`.
2. Each cycle builds context: REST candles at 1m, 5m, 1h and 4h, recent events, and market structure.
3. Three LLMs analyze each symbol in parallel: Claude Opus 4.8, GPT-5.5 and Gemini 3.1 Pro.
4. The committee requires at least 2 providers, a weighted agreement of at least 0.667, and average confidence of at least 0.58.
5. The trade then passes through the anti-whipsaw rail and the risk manager: 1% risk per trade, 5% notional, 30% exposure, 3x leverage, and 3%/7% daily/weekly loss halts.
6. Exits are ATR-based: stop-loss = clamp(ATR% x 1.25, 0.8%, 8%), take-profit = stop-loss x 1.6.
7. Orders are market orders with attached TP/SL.
8. Background workers record outcomes from Bybit closed PnL, score rejected trades counterfactually, and recalibrate daily.

**v2 dark lane (Loop 37).** A mechanical 4h trend rule writes one `direction_evaluations` row per cycle with no live effect. It still runs today: 2,014 rows through 2026-11-27 [DB]. No registered experiment uses it any more.

**Architecture.**
- A modular monolith of 10 Gradle modules: `app`, `core`, `strategy`, `storage`, `bybit`, `santiment`, `ai-common`, `ai-anthropic`, `ai-openai`, `ai-google`. Wired with Koin, Exposed over Postgres 17 + pgvector, Ktor clients.
- Deployed by Coolify (cloud control plane) to one server: 2 vCPU, 3.9 GB RAM, 4 GB swap, 48 GB disk [host]. The same server also hosts an unrelated app, TgSummary.
- A push to `main` auto-deploys to production. Preview deploys are disabled because they historically carried real-money Bybit keys.
- There is no CI in the repository.

## 4. Timeline

| Period | Phase | Commits [git] |
|---|---|---|
| 2026-03 / 04 | Architecture decisions (ADRs 001-006), core rebuild, Bybit and Santiment collectors, storage, AI providers, decision engine, outcome capture, self-calibration | 7 / 57 |
| 2026-05 | Ops hardening, telemetry, Santiment plan, first production deploy (Coolify app created 2026-05-27); the database was cleared on 2026-05-29 and the loop documents started | 25 |
| 2026-06 | Loops 6-36. 06-01: first decisions and first paper trade. Exits, reconciliation and integrity fixes; then a series of edge tests (horse race, restraint, RAG, trend-align, herding audit, candidate-set replay) | 68 |
| 2026-07 | Loop 25 closed as KEEP. 07-10: v2 pivot (trend engine, shipped dark). 07-27: Gate B1 FAIL. 07-28: flat-park | 25 |
| 2026-08 | 08-26: Gate B2 terminal FAIL; agent docs made cross-agent; Java 21 migration | 5 |
| 2026-09 to 11 | No commits. Disk full around 09-25; production down until 11-27 | 0 |
| 2026-11-27 | Git history rewritten to change the author email (hashes remapped in docs); disk outage found and production restored | 1 |

Unmonitored stretches before the outage: 06-16 to 07-07 (three weeks) [ledger:581] and 07-13 to 07-24 [ledger:628].

## 5. Experiment history

### 5.1 Key results in order

| Date (2026) | Loop or entry | Result | Decision |
|---|---|---|---|
| 05-29 | Loop 5 observe | No trades: models starved of context (confidence 0.40 / 0.51 / 0.58) | add context |
| 06-01 | Loop 6 context enrichment | First decisions ever (consensus confidence 0.65 / 0.61) | keep |
| 06-02 | Loops 8, 11 ATR exits | Grid backtest negative (avgR -0.202, PF 0.73); signal-conditioned run positive on 85 entries over about 4 days (ATR avgR +0.386, PF 2.2) | enabled in DEMO |
| 06-02 to 06-10 | Loops 9-16, 18, 20, 23, 28 | Integrity work: honest position resolution, PnL capture fixes, orphan handling, fail-closed position reads, watchdog, reconciler race | keep |
| 06-04 | Loop 19, 600-candidate exit sweep | No candidate beat the incumbent; exits frozen (ADR-006) | freeze |
| 06-05 to 06-08 | Loop 22, confidence gate 0.60 to 0.58 | Nothing changed (in-band cohort empty) | null |
| 06-06 | Loop 24, breakeven ratchet | Paired change ~0, lower bound < 0 | NO-GO |
| 06-09 | ER/Choppiness pre-check | AUC 0.46-0.63; does not separate chop losers from winners | rejected |
| 06-09 to 06-15 | Loops 27, 32, 33 RAG memory | Veto +0.93R at N=50 with lower bound -0.19; soft discount -1.78R | "EXHAUSTED" [ledger:549-550] |
| 06-13 | Loop 29 horse race (44 trades) | AI +0.55R (PF 1.02), random -6.33R, naive 4h trend +10.95R (PF 1.41); confidence intervals straddle 0 | "edge is BETA" |
| 06-13 | Loop 30 value of restraint | +7.25R, CI [-26.5, +40.8] | do not loosen gate |
| 06-15 | Loop 34 trend-align filter | +5.69R, lower bound -0.12 (2 of 3 clauses passed) | not advanced |
| 06-16 | Loop 35 herding audit (391 units) | Providers agree pairwise with kappa 0.87-1.00; hit rates 0.50-0.55; effective N about 1 | aggregation retired |
| 06-16 | Loop 36 candidate-set replay | Consensus 40.4R vs always-trade 42.0R vs trend 42.0R vs random -24.5R | confirmatory |
| 07-07 | Loop 25 close: anti-whipsaw | 51 cooldown blocks avoided 35 losses and forwent 16 wins, saving a net 17.1R; breaker 4/4 losses avoided; CI upper bounds scrape 0 | KEEP as standing rail |
| 07-10 | Loop 37 v2 pivot | Cost case: gross +6.5 bps vs -11.7 bps execution drag and -4.6 bps AI | trend engine shipped dark |
| 07-13 | Prior-forming backtests | AI -21.2R, trend -18.6R, random -21.2R; restraint -35.1R | priors only |
| 07-27 | Gate B1 (330 rows, 5 arms) | Every arm negative in the first half; best `daily_agreement_f0.05` -9.56R; committee -12.69R | FAIL, no flip |
| 07-28 | Loop 38 | Flat-park: AI cap 0, Santiment off | park |
| 08-26 | Gate B2 (560 fresh rows, one look) | 14 trades, -0.66R, PF 1.45, failed 5 clauses; pooled with July 31 trades, -10.22R, PF 0.79 | TERMINAL FAIL [ledger:677-684] |

### 5.2 Strategy families and status

| Family | Best evidence for | Evidence against | Status |
|---|---|---|---|
| 3-LLM committee | Loop 11 positive on 85 entries over 4 days; abstaining in choppy markets looked useful (+90R, lower bound +0.002) [ledger:623] | Direction about as good as random; naive trend beat it; kappa 0.87-1.00 | Removed by the park |
| Context enrichment | Unlocked the first decisions | None | Kept (moot while parked) |
| ATR exits | Signal-conditioned backtest | Grid sweep found no improvement | Frozen, live |
| Anti-whipsaw rail | 51 blocks saved a net 17.1R | CI upper bounds touch 0 | Kept as a standing rail |
| Confidence-gate tuning | None | No effect | Null |
| RAG experience memory | Early 2/2 vetoes | Collapsed at larger N | Exhausted; never wired live |
| ER/Choppiness gate | None | AUC <= 0.625 | Rejected |
| Volatility-scaled sizing | Research recommendation | The 5% notional cap makes notional flat already | Demoted, never built |
| Self-calibration / trust | Fixed a SHORT-inversion bug | Trust never became binding (below 50 samples per model) | Inert |
| Santiment on-chain | ADR-002 thesis | 90-day kill test expired unmet; zero consumers in v2 | Disabled, subscription cancelled |
| v2 4h trend (`daily_agreement`) | Beat always-trade descriptively in B2 | Failed B1 and B2; pooled -10.2R | Closed |
| Maker-first execution | About 11 bps/trade saving modeled [ledger:613] | Never built; Gate A never run | Not tried |
| Funding / basis carry | Raised in a retired research bundle | Never registered | Not tried |
| Universe expansion (more symbols) | Proposed 2026-05-29 | Never acted on | Not tried |

## 6. Results

### 6.1 Live paper trading [DB]

| Measure | Value |
|---|---|
| Decisions | 200 (94 long, 106 short), 2026-06-01 to 2026-07-28 |
| Closed trades | 190, from 2026-06-02 to 2026-07-29 |
| Win rate | 37.9% |
| Average / sum of per-trade PnL % | -0.144% / -27.45 pp |
| Best / worst trade | +4.20% / -3.00% |
| Exit mix | 117 stop-loss (avg -1.24%), 72 take-profit (avg +1.67%), 1 unknown |
| By month | June: 106 trades, -13.44 pp, 39.6% win. July: 84 trades, -14.00 pp, 35.7% win |
| Demo equity at first and last close | 169,407 to 165,221 (-2.5%); peak 169,759, low 159,809 |

The starting equity is not documented. An early ledger row shows 172,636 [ledger:213]; measured from there the change is -4.3%. Fees, slippage and funding are netted into closed PnL and never broken out (`context.md` section 10). The last cumulative USD figure in the ledger is -$349.07 at 132 outcomes [ledger:582].

The ledger's freeze figure is 189 outcomes, 38.1% win, -26.64 pp [ledger:674]. One more trade closed on 07-29, which explains the difference from 190.

### 6.2 Against the ADR-001 stop rule

BTC price [DB]:
- 2026-06-01: 72,673
- 2026-07-29: 63,902 (-12.1% over the trading window)
- 2026-08-26: 78,498
- 2026-11-27: 61,823

Over the trading window the bot lost less than BTC buy-and-hold. It traded both long and short, though, so being flat (0%) is the more relevant baseline, and it lost money against flat. The registered gates measured exactly that: performance against flat and against always-trade, in R.

### 6.3 Registered gates

- **Gate B1:** all five trend arms negative.
- **Gate B2:** the frozen arm made -0.66R on 14 fresh trades.
- **Pooled B1 + B2:** -10.22R on 31 trades, with paired lower bounds of -0.193 against flat and -0.018 against always-trade.

Terminal report: `docs/ops/loop/artifacts/gate-b2-terminal-1787255345055.md`.

## 7. Costs

| Item | Amount | Source |
|---|---|---|
| AI API calls | $478.30 over 4,173 calls, 2026-05-29 to 2026-07-28: Anthropic $197.74, OpenAI $195.98, Gemini $84.57. June $249.16, July $223.72 | [DB] |
| AI before 2026-05-29 | Unknown: the database was cleared that day | [DB] |
| AI per day | About $7-8 at a 120-minute cadence | [ledger:158, :632] |
| Santiment | $249/month for the Sanbase Max plan (the docs also mention $399 and $999). Start date and exact cancellation date not recorded; cancellation confirmed by 2026-08-26 | [ledger:603, :660]; `current.md` |
| Combined burn while active | "~$490/mo" | [ledger:660] |
| Hosting and Coolify | Not documented | - |
| AI and Santiment since the park | $0 | [ledger:674] |
| Owner time | Not documented. 37 commit days over 8 months; long review cycles (for example 10 review rounds, 42 findings for the Gate A/B tooling) | [git], [ledger:607] |

Modeled trading costs: taker fee 5.5 bps plus 2 bps slippage per leg, maker fee 2.0 bps [ledger:593].

AI call reliability: of 4,173 calls, 4,023 succeeded, 78 returned malformed responses, 59 failed and 13 timed out [DB].

## 8. Production state on 2026-11-27

**The outage.**
- The 48 GB root disk was 100% full, so Postgres could not write its lock file and crash-looped; it had restarted 24,215 times. The bot could not reach the database and crash-looped as well (78,474 restarts).
- Nightly backups failed from at least 2026-09-28. Empty dump files start on 2026-09-26, and the 2026-09-23 to 09-25 dumps are probably incomplete.
- The database ran briefly from 2026-10-29 to 2026-11-03, when six full backups succeeded. It filled again by 2026-11-04.
- Coolify's 80% disk alert never fired.

**What filled the disk.**
- `market_events`: 27 GB, which is 16 GB of rows plus 10 GB across five indexes, and about 41 million rows. It has no retention.
- Local backups: 8.3 GB.
- Docker images and build cache, and system logs.

**Recovery done today.**
- The 2026-11-03 backup (1.2 GB, SHA-256 verified) is copied to `~/Backups/marketdump/`.
- Docker build cache, one old image, and 704 MB of journald logs were removed.
- Postgres recovered cleanly. The bot has been healthy since 08:04 UTC with its parked settings: DEMO, PAPER, AI cap 0, Santiment off, 0 positions.

**Still at risk.**
- Only about 560 MB is free. Of the remaining free space, 2.2 GB is reserved for root-owned processes.
- The collector writes roughly 0.2-0.5 million rows a day, about 130-370 MB.
- The 03:00 UTC nightly backup (about 1.2 GB) will likely fill the disk again.

**Deployed code.**
- The running image is the Java 21 build from the pre-rewrite commit `32e6ce4` (now `ef6d2b5`), so Java 21 reached production at some point after 2026-08-26 without a ledger entry.
- Today's push of the rewritten history triggered a deploy. That deploy failed because the database was down, and Coolify rolled back to the same Java 21 image.

**Security and access.**
- The AI and Santiment API keys have been removed from Coolify's environment settings. Revoking them at the providers is not confirmed.
- Real (non-demo) `BYBIT_API_KEY` and `BYBIT_SECRET_KEY` entries still exist in both production and preview scopes.
- The server accepts root password login over SSH.
- This Mac's SSH key was authorized on the server today.

**Documentation is stale.** `current.md` (2026-08-26) still describes the system as healthy. `context.md`, labelled stable, still says "0 trades all-time".

## 9. Assets that exist

**Code**
- Bybit ingestion, demo execution, and position reconciliation, all hardened by many integrity fixes.
- Safety rails: risk manager, anti-whipsaw, fail-closed reads, spend cap, watchdog.
- An offline harness: decision replay, horse-race baselines, counterfactual scoring of rejected trades, trend sweep, maker-fill replay, and exit sweeps.

**Data [DB]**

| Table | Contents |
|---|---|
| `market_events` | About 41M rows, 2026-05-28 to now: price ticks, open interest and funding, liquidations, a few candles. A gap from about 2026-09-25 to 2026-11-27 |
| `decisions` | 200 rows |
| `decision_outcomes` | 190 rows |
| `non_actions` | 889 rows, all counterfactually scored |
| `analysis_results` | 4,023 rows |
| `ai_call_audits` | 4,173 rows, with prompt and response excerpts |
| `direction_evaluations` | 2,428 rows (414 committee, 2,014 dark trend) |

**Archives**
- The 2026-11-03 database dump: on the server and on this Mac.
- The raw history compresses to about 19 bytes per row with xz (one day: 69.9 MB CSV to 3.4 MB).

**Knowledge**
- The ledger: a pre-registered falsification log covering about 38 loops.
- 15 research bundles in `docs/ultra/`, with their later outcomes recorded.
- 6 ADRs and about 45 distinct specs.

## 10. What is established, rejected, and open

**Established** (per the ledger, mostly as "sign, not proof" on small samples):
- Context enrichment was needed for the models to decide anything.
- The outcome-capture pipeline works end to end.
- The 3 LLMs agree so often they act like one model, and their direction behaves like a 4h trend follower, about as good as random on taken trades.
- Lowering the confidence gate does nothing.
- The anti-whipsaw rail saves losses in chop.
- All-in costs are about 2.5 times the gross edge.
- Santiment adds nothing measurable.
- The `daily_agreement` trend family is closed.

**Rejected:** ER/Choppiness gate, RAG veto and discount, breakeven ratchet, Wilder-RMA ATR, aggregation upgrades (Surprisingly Popular, correlation discount, trust re-tune), volatility sizing as the lead lever, diversification / mean-reversion / regime-classifier as next steps, and 1- or 2-provider committees.

**Open or never tried:**
- Maker-first execution (Gate A never ran).
- Funding or basis carry.
- More symbols or a different universe.
- Different timeframes.
- RAG as a timing or sizing signal.
- Raising reward:risk or a true trailing stop.
- Fee, slippage and funding attribution.
- The bandit and evolutionary-search phase.
- Any live-readiness work.

**Caveats on the evidence:**
- About 190 trades on two highly correlated symbols over roughly two market regimes (a down-leg, then chop).
- Unresolved doc inconsistencies:
  - Loop 36 cites a 0.6 gate, while 0.58 was kept [ledger:417 vs :573].
  - The equity baseline is unreconciled.
  - The pre-2026-05-29 history was cleared.

## 11. Options for the next research to evaluate

Each option below lists what it involves and what it costs. Choosing is not this document's job.

| Option | What it involves | Ongoing cost | What it keeps or loses |
|---|---|---|---|
| A. Stop | Archive the code and data (compressed market history about 0.8 GB, plus the DB dump); revoke keys; remove the Coolify app and database; record a closing ledger entry | Near zero | Keeps the knowledge and data offline; loses the running collector |
| B. Suspend cheaply | Stop the collector or add retention; keep the database small; set clear restart conditions | Server only | Keeps a running base; needs a decision on what data is worth collecting |
| C. Continue within the current frame | Register a genuinely different family on untouched data, as the ledger requires: for example maker-first execution, funding or basis carry, or a wider universe | Server, any data or AI costs, owner time; results need weeks of accrual at the current cadence | Uses the existing harness and rails; the evidence so far says cost and edge are the binding constraints |
| D. Pivot | Reuse parts (ingestion, replay harness, experiment discipline) for a different goal, such as a research or data tool, a different market or timeframe, or a non-trading project | Depends | Depends |

Questions the research should answer:
1. Is there a plausible, documented edge for a solo operator in BTC/ETH perpetuals at a 2-4h cadence, after taker or maker fees and funding? Which strategy families have public evidence of surviving costs?
2. Do any of the untried families (maker-first, carry, universe expansion) have a cost structure that fits the measured gross edge of about 6.5 bps?
3. What sample size and calendar time would one registered test of a new family need at 2 symbols and 120-minute cycles? Does widening the universe change that materially?
4. What is the cheapest way to keep the option open (Option B) without repeating the unmonitored outage?
5. Which parts of this codebase, if any, carry over to a different goal?

## 12. Questions only the owner can answer

- What is the project for now: profit, learning, a portfolio piece, or a tool for something else?
- How much time and money per month is acceptable, and for how long before re-deciding?
- Is real-money trading ever an intended end state? If so, what bar would justify it?
- Would you accept a non-directional or lower-frequency strategy, or is AI-driven analysis the point?

## 13. Sources

- `AGENTS.md`; `docs/ops/loop/{README,context,current,ledger}.md`; `docs/ops/loop/artifacts/gate-b2-terminal-1787255345055.md`.
- `docs/adr/001-006`; `docs/ultra/` (README and 15 bundles); `docs/specs/` and `docs/specs/completed/`.
- Production reads on 2026-11-27:
  - tables `decisions`, `decision_outcomes`, `ai_call_audits`, `non_actions`, `analysis_results`, `direction_evaluations`, `market_events`;
  - Coolify application, database, backup, server and audit records;
  - server `df`, `docker`, and container logs.
