---
status: accepted
date: 2026-06-04
authors: Artur Sibagatullin
deciders: Artur Sibagatullin
---

# ADR-006: Adaptive Exit Tuning & Counterfactual Evaluation

**Parent ADR:** [ADR-001: System Architecture](001-system-architecture.md) §11.5 (Self-Calibration)
**Related:** [ADR-003: Bybit API v5 Integration](003-bybit-integration.md) §11.2–11.4 (exits + reconciliation) · [ADR-005: Signal-Driven Position Exit via Reversal Consensus](005-position-exit-reversal.md) §7 (referenced this ADR before it existed)
**Sources:** spec `docs/specs/260601.2026-cp0-adaptive-exits.md` · spec `docs/specs/completed/260604-bp0prime-nonaction-ope-scorer.md` · 3-way deep-research `docs/ultra/260604-autocalibrate-atr/` (Codex + Gemini + Claude, `--effort high`)

## 1. Context

ADR-005 §7 (Q4, Q5) deferred "exit-quality / self-teaching-exit" decisions to a then-unwritten **ADR-006**. This is that ADR.

Two things shipped during Loops 8–18 that need a durable contract:

1. **C.P0 — volatility-adaptive (ATR) exits + risk-based sizing + a lookahead-free backtest gate** (`34a34c7`), enabled in DEMO at Loop 12 (`MARKETDUMP_EXIT_ATR_ENABLED=true`). SL/TP are now derived from candle ATR by `AtrExitPlanner` instead of the legacy fixed +3% TP / 20% SL. The four levers — `exitAtrStopMultiplier=1.25`, `exitRewardRiskRatio=1.6`, `exitAtrPeriod=14`, `exitAtrInterval="60"` — are hand-set **global constants**.
2. **B.P0′ — NonAction counterfactual scoring (OPE-lite)** (`52f14e2`): an eval-only worker that scores rejected `NoAction` decisions under the production exit policy over real forward klines, to measure whether the `minConsensusRatio` (0.6) gate rejects profitable trades.

The open architectural question: **how should the exit parameters be tuned over time — by an AI engine or a math/statistical algorithm; dynamically per-regime or statically; and is any of it justified at the current sample size?**

**Reality check (the binding constraint):** as of 2026-06-04 there are **12 realized closed outcomes** (9 TP / 3 SL, paper) — far below the `minOutcomesForSelfTeaching = 50` floor. The exit policy is also the *measurement instrument* for the entry edge: changing it makes prior/future outcomes non-comparable (a non-stationarity trap).

## 2. Decision Drivers

- Optimize the OEC = **net risk-adjusted realized PnL** (per-trade expectancy in R-multiples), not raw PnL or win rate.
- Preserve the hard lookahead-free invariant enforced across the codebase.
- Avoid premature optimization / overfitting at tiny N; avoid corrupting the outcome series mid-measurement.
- Reuse, don't reinvent: the backtest objective (`ExitRuleBacktestRunner`) and the self-teaching safety machinery (`SelfCalibrationWorker`) already exist.
- Auditability + determinism on the trading path.

## 3. Options Considered

| Option | Verdict |
|--------|---------|
| **A. LLM selects exit parameters** (per-decision or per-regime) | ❌ Rejected — nondeterminism, latency, cost, narrative-overfit, lookahead risk on the trading path; no edge over ATR's numeric volatility signal. |
| **B. Online auto-calibration NOW** (extend self-teaching to exits immediately) | ❌ Rejected — N=12; would overfit and reset the outcome series. |
| **C. Dynamic / regime / per-symbol / per-confidence exits NOW** | ❌ Rejected — splits an already-tiny sample (~4/bucket); statistically unserious. |
| **D. Freeze exits + build an eval-only offline sweep/proposal harness; gate any live change** | ✅ **Chosen.** |
| **E. Keep AS IS forever (never tune)** | ❌ Rejected — leaves measured +EV on the table once the sample supports a change. |

3-way deep-research (Codex, Gemini, Claude, all `--effort high`) reached **unanimous** support for D.

## 4. Decision

### 4.1 Freeze the live exit geometry
The incumbent ATR config stays unchanged in DEMO while the outcome sample accumulates. No live exit-parameter change until the §4.4 gate is met. The exits are the measurement instrument — we do not recalibrate the instrument mid-measurement.

### 4.2 Mechanism — math, not AI
Exit parameters are chosen by a **deterministic statistical/optimization algorithm** fit to the backtest objective. An LLM has **no role on the trading path** for exit geometry. The only acceptable LLM roles are off-path: summarize sweep reports, propose grid hypotheses, flag anomalies for human review. (Hybrid ceiling, if ever pursued: an LLM may vote a *qualitative regime* during entry consensus → a deterministic lookup maps it to pre-backtested numbers; the numbers stay math-chosen.)

### 4.3 Static-global now; dynamic only at per-bucket scale
One global parameter set. SL is *already* volatility-adaptive (scales with ATR%). Conditioning the multiplier / R:R / period / interval on regime, symbol, or confidence is deferred until **≥50 closed outcomes per bucket** (not 50 total). Per-confidence exits are explicitly suspect — confidence is evidence about entry *direction*, not stop geometry. Until then, segment by symbol/regime for **diagnostics only**.

### 4.4 The enable/replace gate (durable contract)
The existing enable gate (`ExitRuleBacktestRunner.isEnableEligible`) stays: **avg-R > 0 ∧ profitFactor ≥ 1.2 ∧ ATR beats fixed** on risk-normalized avg-R (SL-first conservative tie-break). For **any data-driven LIVE exit change** (replacing the incumbent), ALL of:

- ≥ **50 real closed outcomes** under the unchanged incumbent (matches `minOutcomesForSelfTeaching`).
- ≥ **200 signal-conditioned backtest entries** (not grid-fallback), ≥ 50 per major traded symbol, ≥ 60 calendar days covered.
- Candidate beats incumbent on **paired out-of-sample** evaluation: 95% **block-bootstrap** (resampled by day/decision-cluster, not by candle) lower bound of Δ mean net-R **> 0** (preferably ≥ **+0.05 R/trade**).
- Candidate also clears the absolute floors (avg-R > 0 ∧ PF ≥ 1.2).
- **One** parameter set changes per approved step, via spec → review → **human confirm**.

**Auto-apply** (a worker flipping config without a human) is held to a stricter bar: ≥ 150 closed outcomes under stable plumbing + repeated proposal agreement across multiple calibration windows.

### 4.5 Counterfactual evaluation — B.P0′ OPE (shipped)
`NonActionScoringWorker` (`52f14e2`) is eval-only: it scores rejected NoAction decisions under the production exit policy over real forward klines, backfills `non_actions.hypothetical_outcome_percent` + `reviewed_at`, and emits a per-cycle `NONACTION_OPE_SUMMARY`. It never places orders (no `TradeExecutor`/`BybitRestClient` in its constructor), is lookahead-free, and is deliberately **not** a `/readyz` readiness gate. First read (N=25 rejected / 12 taken): rejected region avg **+0.75%, 76% profitable** vs taken **+1.05%, 75% win** → the gate is directionally well-calibrated but the rejected region is net-positive (a future gate-loosening candidate, governed separately — see §7 #3).

### 4.6 The offline sweep / proposal harness (planned, eval-only)
Extend `ExitRuleBacktestRunner` from "evaluate the current `AppConfig`" into a **sweep/proposal mode** over `config.copy(...)` candidates. Objective = `avgRMultiple` (report PF / expectancy / MAE / unresolved / both-touch too — never optimize one fragile metric; regularize against trade-count drop-off). Search space (initial, deliberately small): interval {5,60,240} · period {10,14,21,28} · stopMult {1.0,1.25,1.5,1.75,2.0} · R:R {1.2,1.4,1.6,1.8,2.0}; clamps unchanged. Protocol: rolling, time-ordered walk-forward (no shuffled folds). When/if an online calibrator is added, reuse `SelfCalibrationWorker`'s shrinkage (`sampleFactor`), per-cycle clamp, drift clamp, min-sample gate, and audit-below-threshold snapshots; **propose-and-persist**, human flips. Two caveats: the grid-fallback entry generator is mechanics-only (it does not measure signal quality), and `NonActionScoringWorker` cannot be repurposed as a multi-config evaluator without refactor (it scores only the current policy and terminal-skips primary-ATR-unavailable) — the sweep belongs in the backtest runner.

### 4.7 ATR computation
`AtrExitPlanner.atrOf` currently uses a simple arithmetic mean of true ranges. **Wilder's RMA** (α = 1/period) is the **#1 candidate** to evaluate through §4.6 (lowest degrees of freedom, standard ATR, removes the SMA window-exit discontinuity) — but it changes live outcomes, so it earns a flip only by clearing §4.4, not by blind apply. Yang-Zhang / exotic estimators are rejected for 24/7 crypto perps (more complexity, another overfit path).

## 5. Consequences

**Positive:** keeps a clean, stationary outcome series accumulating; gives a risk-free way to research exits now (eval-only harness); records the gate so future loops can't quietly overfit; gives the dangling ADR-005 references a home.

**Risks accepted:** the incumbent config may be sub-optimal for longer than strictly necessary — we accept leaving measured +EV on the table until the gate clears, because the non-stationarity cost of changing early is worse. Mitigated by the OPE + backtest continuously measuring the gap.

**Testing:** the planned harness is eval-only and lookahead-free (same invariants as B.P0′); proposals are audited but never auto-applied below the §4.4 bar.

## 6. Implementation Status

| Component | Status |
|-----------|--------|
| `AtrExitPlanner` (ATR SL/TP geometry) | ✅ Implemented (`34a34c7`) |
| `ExitRuleBacktestRunner` enable gate (avg-R / PF / beats-fixed) | ✅ Implemented (`34a34c7`) |
| ATR exits enabled in DEMO | ✅ Live (Loop 12) |
| `NonActionScoringWorker` (B.P0′ OPE-lite) | ✅ Implemented (`52f14e2`) |
| Offline sweep / proposal mode (`config.copy()` candidates) | 🔲 Planned (eval-only; next exit loop) |
| Wilder-RMA candidate evaluation | 🔲 Planned (first candidate in the sweep) |
| Online exit auto-calibration (gated) | 🔲 Deferred — needs the §4.4 gate + a durable bounds contract here |
| Dynamic / regime / per-symbol exits | 🔲 Deferred — needs ≥50 outcomes per bucket + a defined regime classifier |

## 7. Open Questions

| # | Question | Status |
|---|----------|--------|
| 1 | Exact objective regularizer (penalty shape for trade-count drop-off)? | Open — decide in the sweep-harness spec |
| 2 | HIGH_VOLATILITY / regime classifier (also ADR-005 §7 #7) — define before any dynamic exit | Open — prerequisite for §4.3 |
| 3 | Gate-loosening loop (`minConsensusRatio` 0.6 → lower) per the OPE rejected-region signal | Open — its own loop; live-trading change → full spec→review→confirm |
| 4 | Position sizing interaction (sizing-from-stop-distance) when the stop geometry changes | Open — re-validate sizing on each exit change |

<!-- authored 2026-06-04 — Loops 8–18 + docs/ultra/260604-autocalibrate-atr 3-way deep-research (codex+gemini+claude, --effort high) -->
