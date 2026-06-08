# 0/8 losing streak → regime detection? — 3-way ultra synthesis (2026-06-08)

Question: the bot took 0 wins in its last 8 closes (all STOP_LOSS) when the market went from a clean downtrend into chop. Proposed next loop = build market-regime detection and stand down in RANGE. **Challenge it.**

Sources: Codex (llm-proxy, high-effort, 850s), Gemini (llm-proxy, 230s, after a transient network retry), Claude subagents (data-digger insertion-map + Explore indicator inventory) + prod DB/logs.

## Consensus (all three agree — high confidence)
1. **Do NOT deploy a regime stand-down reactively off 8 losses.** Evaluate offline first; a live gate from this sample is overfitting.
2. **The streak is statistically significant, but tiny in dollars.** P(≥1 run of 8 losses in 30 IID trades): ~2.2% @55% win, ~0.9% @60%, ~0.3% @65%, ~0.11% @70% (Codex; Gemini concurs). So the edge genuinely degraded — but the equity impact is ~0.04–0.40%/trade (5% sizing binds before the 1% risk budget — `PositionSizer.kt:15`), weekly portfolio still +0.2%. No emergency.
3. **Codex caveat the others missed:** 8 losses prove *something* is off but do **not prove RANGE is the cause**. BTC/ETH are correlated and the 3 LLMs share inputs → effective sample << 8 independent bets. "Chop" is the most plausible read of the data, not a proven fact — the backtest must confirm a regime filter would actually have helped.
4. **`MarketRegime` is dead plumbing** — defaulted `UNKNOWN` on AnalysisResult/TradingDecision/DecisionOutcome, hardcoded at `OutcomeReconciliationWorker.kt:300`, never classified anywhere.
5. **The 60-min cooldown is inert** — entry-timed, memory-only, and shorter than the 120-min deployed cycle (240 default) → it expires before the next cycle and gives zero anti-whipsaw protection (`RiskManagerImpl.kt:248`, set at `AnalysisCycleWorker.kt:365`).
6. **No dedicated AI regime agent** — the providers are already instructed to establish 4h/1h regime (`AiPromptBuilder.kt:46`); another LLM call adds correlated narrative error. If classifying, use a **deterministic** indicator.
7. **Both providers independently picked the Kaufman Efficiency Ratio** as the simplest robust classifier (parameter-light, computed on klines already fetched), with hysteresis and fail-open on UNKNOWN.

## The key reframe — anti-whipsaw > regime classifier (as the first move)
The near-term lever is **not** the classifier; it's that the cooldown is genuinely mis-designed. Fixing it is a **regime-independent correctness fix** (the cooldown was clearly meant to prevent rapid re-entry and is neutered), so it is **not** "overfitting to 8 trades" — distinguishing it from the classifier, which *is* a reaction to this episode.

**Claude's correction to Gemini's mechanism (verified in code):** `setCooldown` is anchored to the **open** time (`AnalysisCycleWorker.kt:365`), not the close. So Gemini's "bump `MARKETDUMP_COOLDOWN_MINUTES` 60→480, zero-code" only blocks re-entry for trades held *shorter* than the window — it helps the fast whipsaws (0.3–1.8 h holds) but does nothing for the slow bleeds (22–36 h holds), and it would *also* block re-entry after fast **winners** (killing trend continuation). The surgical fix is Codex's **post-`STOP_LOSS`, close-anchored, per-symbol lockout** (loss-triggered only) — which Gemini wrongly dismissed as "redundant."

## Divergence
| Topic | Codex | Gemini | Claude |
|---|---|---|---|
| First action | Finish 0.58 exp; then **post-STOP_LOSS lockout** (durable, close-anchored) | **Bump cooldown 60→480 NOW** (env-only) | Post-stop close-anchored lockout (agree Codex); env bump is blunt + mis-anchored |
| Classifier | 1h **ER(24)**, RANGE after 2 closes ≤0.20, exit ≥0.35, fail-open | 4h **ER(14)**, chop <0.25, trend >0.35 | ER plausible; backtest both TFs; needs sequential-state harness |
| Validation | suppressed=0 scoring, chronological holdout, ≥70% opportunity retention, 95% CI ΔnetR>0, PF≥1.2; existing sweep "walk-forward" is **not** real OOS (`ExitSweepRunner.kt:234`) | inject ER into grid, >20% avgR uplift + PF≥1.2 | harness grids *independent* entries → can't model a sequential cooldown today (extension needed) |
| Do nothing? | rejects complacency; streak ≠ proven range | edge broken, but warns a filter starves the N=50 gate | tiny $; one-variable discipline; cooldown gap is real regardless |

## Synthesized recommendation — sequence, don't stack
1. **Close Loop 22 (0.58 gate) as the documented null** (already decided) — clears the deck for one clean variable.
2. **First live experiment = post-`STOP_LOSS`, close-anchored, per-symbol cooldown** (anti-whipsaw). The cheapest *correct* robust win; fixes a real latent gap, not the streak. Small scoped code change, ENV-gated, watchdog-supervised. Sub-decision: validate offline (needs harness extension to sequential position state) **or** run as a low-risk ENV-gated live trial with an explicit prediction (it only *reduces* post-loss trading — a safe direction — and dollar risk is tiny).
3. **Regime classifier (Kaufman ER) = a separate, OFFLINE-FIRST experiment** (zero live risk, can run in parallel since it doesn't touch live). Deterministic ER + hysteresis + **suppressed-opportunity-scored-as-zero** (ΔnetR = filteredR − baselineR), chronological holdout, ≥70% opportunity retention, PF≥1.2, 95% CI ΔnetR>0. **The LAG trap is the kill-risk** (standing down right as the trend resumes → a 1-bar whipsaw becomes a missed trend leg); the backtest must show it does NOT disproportionately drop the big trend-initiation winners.
4. **Methodology debts surfaced:** the ExitSweep "walk-forward" isn't a genuine OOS promotion gate; any regime/whipsaw backtest must score suppressed trades as zero (not silently drop them); model BTC/ETH correlation when judging significance.

**Bottom line:** the proposed "build regime detection now" is the *wrong first move* — all three agree. The disciplined path is close-0.58-null → one clean anti-whipsaw cooldown experiment (the genuine, regime-independent fix) → regime-ER classifier evaluated offline as a separate later loop. No emergency forces a hasty change; the dollar damage is ~1%.
