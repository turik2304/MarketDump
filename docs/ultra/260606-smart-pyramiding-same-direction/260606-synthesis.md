# Smart / selective pyramiding (`same_direction`) — 3-way ultra synthesis (2026-06-06)

Question: can we do SMART, SELECTIVE pyramiding (not every same-direction signal), maybe via an AI agent with a prompt — and is it even worth it? Challenge it.

Sources: Codex (llm-proxy, 12min/118k out), Gemini (llm-proxy), Claude subagents (Explore + data-digger) + live prod DB.

## Consensus (all three agree — high confidence)
1. **Architecture is one-position-per-symbol+side (Bybit one-way mode).** Positions are keyed `symbol_side` (`PrivateAccountState.kt:31-57`; `BybitTradeExecutorImpl.kt:106`; `PositionReconciler.kt:98`). A 2nd same-direction "open" does NOT create a leg — Bybit **averages it into the single position**. Decision repo (`findLatestOpenBySymbol`), `OutcomeReconciliationWorker` (sequential-open assumption, `:170-245`) and full-position TP/SL (`BybitTradeExecutorImpl.kt:211-229`) all assume one position/symbol. True multi-leg pyramiding = deep refactor + outcome-attribution breakage.
2. **The `same_direction` guard** is `ReversalGuard.kt:54-61` (returns `Skip("same_direction")` when consensus does not OPPOSE the open side), invoked from `DecisionEngineImpl.kt:186-234`, **before** `RiskManager.assess()` (`:301`). Risk rules never run for a same-direction signal today.
3. **Current risk rules do NOT protect a pyramid.** Per-trade 1% risk is **per-lot** (fresh allowance each add; no aggregate base+add stop risk). 5% max-position is a **per-order clamp**, not an aggregate-symbol check. Correlated-exposure (15%) is **ADVISORY** (`reasons`, not `blockingRules`; `RiskManagerImpl.kt:118-130, 240-246`). Total-exposure 30% / leverage 3x are blocking but don't fire at normal size. Cooldown 60m < cycle, so irrelevant.
4. **The OPE +1.0% is NOT valid pyramiding evidence.** `NonActionScoringWorker` (`:180-236`) simulates each rejection as an **independent fresh entry** with its own ATR stop — ignoring the existing leg's entry/SL/unrealized-R, the worse blended entry, shared full-position exits, repeated-signal clustering from ONE trend episode, and **conditional-sampling/survivorship bias** (a `same_direction` rejection only exists because the first leg had NOT stopped out → samples winning regimes). "70 × +1%" ≈ a dozen trend episodes, upward-biased.
5. **Do NOT add a dedicated LLM call for the add decision.** Redundant with the 3-provider analysis that already ran, correlated with the entry opinion (not independent), bad at geometric/aggregate-risk math, costly/latent/unauditable. Reuse the EXISTING consensus at a higher bar as the confirmation gate.

## Live prod grounding (DB, last ~18-24h)
- 70 historical `same_direction` OPE rows: avg +1.006%, median +1.31%, SD 1.516, worst −3.22%, best +3.94%, 77% "win"; tail = 4 big losers (≤−2%) / 17 big winners (≥+2%). Flat across confidence bands (+0.95→+1.18%). Upward-biased per #4.
- The 0.58-gate experiment is in-flight; do not contaminate it.

## THE KEY REFRAME (Codex, sharpest)
Under the unchanged **5% max-position cap**, pyramiding is NOT "extra exposure." Because ATR stops are < 20%, `PositionSizer` **already hits the 5% cap on the first entry** (`PositionSizer.kt:15-30`). So the real choice is position CONSTRUCTION:
- **Champion:** enter 5% now.
- **Challenger:** enter 3% now, conditionally add 2% on confirmation (aggregate ≤ 5%).
That's **staged entry**, not risk-stacking. Corollary (Claude, from live sizing): with a 2.36% stop and 5% size, a position risks only ~0.12% — **the 5% cap binds far before the 1% risk budget**, so the throttle on "capture more trend" is the **5% cap + exit geometry**, not the `same_direction` guard. Pyramiding bounded to 5% can't raise returns much (same total size); at best it improves entry timing.

## Divergence
| Topic | Codex | Gemini | Claude |
|---|---|---|---|
| Headline | Shadow-test staged-entry FIRST; deterministic gates + existing consensus; no new LLM | DON'T pyramid now; if forced, only add after base SL trailed to breakeven; make correlated-exposure BLOCKING | Reframe to staged entry; survivorship bias makes OPE invalid; bigger levers are cap + exits |
| Mechanism | 3%+2%, +0.5R & 0.75 ATR progress, 3/3 & conf≥0.70, preserve SL/TP, aggregate-stop ≤1% equity, ≤1 add | "Risk-free hybrid": add only when base risk is already off the table | Deterministic gates + existing-consensus confirmation |
| Best alternative | Trailing/partial exits; more symbols | Trailing stops + confidence-proportional sizing | Trailing exits (highest value); raise/relax 5% cap is the real return lever (guardrail change) |

## Incidental findings (verified by Claude)
- **REAL (robustness):** analysis path uses `getOpenPositions()` (fail→`emptyList()`, `:90`) while the confirmed-read `getOpenPositionsOrNull()` (fail→`null`, `:92-114`) already exists. A transient REST failure reads as "flat" → could open and unintentionally average into the live position. Latent TODAY; hard prerequisite for pyramiding. Cheap fix: analysis cycle should use the `…OrNull` variant and treat null as "skip cycle," not "flat."
- **NOT a bug (Codex misread):** fee `2 × 5.5 = 11 bps` round-trip is correct for Bybit's 5.5 bps/side taker; only the `AppConfig.kt:56` comment ("round-trip") is mislabeled (should say "per-side"). OPE numbers stand.

## Synthesized recommendation
1. **As stated ("pyramid same-direction, gated by an AI agent") — not worth doing.** False premise (it's staged entry under the 5% cap, not more exposure), invalid evidence (biased OPE), real refactor/attribution risk (one-position architecture), wrong mechanism (dedicated LLM).
2. **If pursued, reframe to staged entry + shadow-test first.** ONE variable = position construction `SINGLE_ENTRY_5` vs `STAGED_3_PLUS_2`; ENV-gated; deterministic gates (add only into profit ≥+0.5R & ≥0.75 ATR, preserve original SL/TP, aggregate stop ≤1% equity, never add to a loser, ≤1 add, no degraded-data/halt); confirmation via EXISTING consensus at 3/3 & conf≥0.70 — **no new AI call**. Record a dedicated shadow campaign linked to the base decision (NOT `non_actions`); score paired Δnet-R per campaign. Gate: 50 proposals / 30 campaigns / 20 days; promote only if 95% lower bound of Δnet-R > 0 with no worse PF/drawdown and zero simulated guardrail breaches (~140 campaigns for a +0.5pp effect).
3. **Likely-dominant alternatives to run instead:** (a) **trailing / partial-profit exits** (let winners run on the best/original entry — zero added concentration; probably the highest-value next loop), (b) **confidence-proportional initial sizing** (note: capped at 5% today → can only trim weak entries unless the 5% cap is raised, a guardrail change to treat carefully).
4. **Separately:** fix the `getOpenPositions` fail→flat in the analysis path (robustness, independent of pyramiding); fix the fee comment.
