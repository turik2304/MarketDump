# Ultra DeepThink Synthesis — "Train the engine on historical Santiment/Bybit data?"

Date: 2026-06-05 · Sources: Codex + Gemini (llm-proxy, ~60-min deep research) + Claude (3 subagents) · Advisory only.

## TL;DR
The *intent* is good — "use our accumulated history to make the engine smarter" — but two premises need fixing:
1. **Factual:** There is no "ETH 2010" data. ETH launched **Jul 30 2015** (first trade Aug 2015). Only BTC *on-chain* reaches 2009; BTC *exchange* data starts mid-2010 (thin until ~2013). Bybit only exists from 2018/2019 (realistically retrievable ≈ 2020–2021). Deep multi-year Santiment is a **Business/Enterprise** ($1,600+/mo) purchase.
2. **Architectural:** The engine is **LLM-consensus, not a trainable model**. "Train on history" doesn't map to gradient descent here. It maps to **evaluation + calibration**, **RAG/few-shot exemplars**, or **a separate ML model added as a new consensus voter**.

The highest-leverage, lowest-regret move is **historical evaluation & gate calibration on the 2021–2024 Bybit perpetual era**, reusing machinery the repo already has — *not* sourcing ancient data, *not* fine-tuning, *not* full LLM replay.

---

## Consensus (all three agree)
- Engine = trust-weighted **LLM consensus** (`DecisionEngineImpl`, `AnalysisCycleWorker`); 0.6 confidence + 2/3 consensus gates in `AppConfig`. Not a gradient model.
- **ETH-2010 is invalid**; ancient BTC history is thin and regime-irrelevant to modern perps.
- **Reframe "training" → historical EVAL + CALIBRATION first.** Repo already has the primitives (`ExitRuleBacktestRunner`, `ExitSweepRunner`, `NonActionScoringWorker`, `SelfCalibrationWorker`).
- **Scope to the 2021–2024 Bybit perp era.** It's the only regime-faithful, retrievable window.
- **Do NOT** fine-tune first, **do NOT** full-replay through live LLMs (100Ks of calls, cost-prohibitive), **do NOT** naively label candles from future returns.
- Mandatory statistical discipline: walk-forward / purged-embargoed CV, point-in-time correctness, survivorship handling.

## Divergent / unique insights
| Topic | Codex | Gemini | Claude |
|---|---|---|---|
| Headline deliverable | **eval-only `gateBacktest` CLI** (mirror `exitBacktest`): no executor, no keys, walk-forward | Extend `ExitSweepRunner` to sweep the 0.6 / 2-3 gates | Calibrate gate from **`non_actions` data already being collected** (no new data) |
| Look-ahead leak | **`AnalysisContextBuilder.kt:80` fetches *current* data → leaks future in replay; need `asOf`-safe builder** | Notes Santiment metric revision risk | pgvector/`EmbeddingProvider` stub is the RAG anchor; Santiment incomplete-bar / version leakage |
| RAG | Do it *after* replay metrics prove value | **Un-stub Memory (§6 of loop/context.md) = "biggest signal lever"**; vector store of snapshot→forward-return | `historicalExemplars` field on `AnalysisContext` is the clean injection point |
| Add a trained signal | (not emphasized) | Train XGBoost → feed as a prompt field | **New `AiAnalysisProvider` impl auto-joins consensus + gets trust-weighted** |
| Santiment Max depth | n/a | "5 years" | "2 years" (pricing page) — **discrepancy, verify live** |

**Claude's most actionable unique find:** `NonActionScoringWorker` already writes `non_actions.hypothetical_outcome_percent` (counterfactual PnL of every rejected trade), and `decision_outcomes` holds realized PnL of taken trades. **You already have a labeled (confidence, consensus, signal) → outcome dataset accumulating live** — gate calibration needs zero new data sourcing.

**Codex's most important unique find:** the **look-ahead leak** in `AnalysisContextBuilder` — any historical replay is invalid until the context builder is `asOf`-clamped to data ≤ t.

---

## Recommended roadmap (integrated)

### Tier 0 — this week, zero new data, zero live risk
**Calibrate the 0.6 gate (and 2/3 consensus) from data you already collect.**
- Build the eval-only `gateBacktest` / `historicalGateEval` CLI (Codex), patterned after `:exitBacktest`. Public Bybit klines only; **no `TradeExecutor`, no private keys, no live behavior change**.
- Feed it the existing `non_actions` (counterfactual) + `decision_outcomes` (realized) tables (Claude). Output: PnL/hit-rate vs. confidence cutoff (ROC around 0.6) and vs. consensus ratio (around 2/3), **per symbol**, **walk-forward**.
- Acting on the result is a **config change** (`MARKETDUMP_MIN_AVERAGE_CONFIDENCE`, `MARKETDUMP_MIN_CONSENSUS_RATIO`), not new code.

### Tier 1 — prerequisite for any replay: kill the look-ahead leak
- Add an **`asOf`-safe `AnalysisContextBuilder`** that only sees data ≤ t (Codex). This is the single most important correctness item; without it every historical metric lies.
- Build a one-shot **2021–2024 Bybit backfill** job (klines + funding + OI) honoring per-symbol `launchTime` and **retaining delisted symbols** (survivorship). Backfill Santiment for the same window — pin metric `version`, drop incomplete intervals, snapshot as-published (point-in-time).

### Tier 2 — higher payoff: RAG / few-shot exemplars (the "native" way an LLM learns from history)
- Un-stub `EmbeddingProvider` + `EmbeddingsTable` (pgvector). Build a vector store of historical `MarketSnapshot` → labeled forward outcome (Gemini), inject top-k analogues into the prompt via a `historicalExemplars` field on `AnalysisContext` (Claude). Do this **after** Tier 0/1 prove the corpus is sound (Codex).

### Tier 3 — optional research project: a learned signal as a new voter
- Train a classical model (e.g., gradient-boosted regime/return classifier) on 2021–2024 features, expose it as a new **`AiAnalysisProvider`** implementation. It auto-participates in consensus and is trust-weighted by `SelfCalibrationWorker` over time — augmenting, never replacing, the LLM engine.

## What NOT to do
- ❌ Source 2010–2017 data (ETH didn't exist; thin/irrelevant; needs $1,600+/mo Santiment tier).
- ❌ Full historical replay through live LLM providers (cost-prohibitive).
- ❌ Fine-tune any LLM as a first step.
- ❌ Label every candle from naive forward spot return (ignores funding bleed, slippage, intrabar liquidation wicks).
- ❌ Run *any* replay before the `asOf` look-ahead leak is fixed.

## Open items to verify before spending money
- Santiment **Max** real history depth (2yr vs 5yr — providers disagree) and current restricted-metric lag/pricing — check the live pricing page.
- Bybit earliest retrievable REST timestamp **per symbol** — probe the API; docs don't state a floor.
