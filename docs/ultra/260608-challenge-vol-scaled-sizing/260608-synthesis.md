# Ultra DeepThink — CHALLENGE: volatility-scaled position sizing (3-way reconciliation)

**Date:** 2026-06-08 · **Question:** red-team the backlog's #1 lever — "volatility-scaled sizing, size ∝ 1/realized-vol (TSMOM/AQR)." Real edge, redundant double-count, Sharpe-cosmetic, or premature?
**Providers:** Codex (`--effort xhigh`, 738s) · Gemini · Claude (own research + Explore + data-digger + web)

---

## TL;DR — verdict: PREMATURE / mostly Sharpe-cosmetic, with a *latent* (not active) double-count trap

Vol-scaled sizing is **not a clean win and not a clean redundancy.** The deep pass surfaced a subtlety that flips the naive reading:

- **Structurally**, sizing is fixed-fractional on an ATR stop → `qty = (equity×1%)/stopDistance`, and `stopDistance ∝ ATR`, so `qty ∝ 1/ATR` (`PositionSizer.kt:24`). On its face that *is* implicit vol-scaling.
- **But in execution it is masked by the always-binding 5% notional cap.** With the live ATR stop clamp `[0.8%, 8%]` (`AppConfig.kt:61-62`) and `maxRiskPerTradePercent=1%`, the pre-cap recommended notional = `1%/stopFrac` = **12.5%–125%** of equity — always above the 5% cap (`maxPositionSizePercent`). So `min(requested 5%, recommended ≥12.5%, 5%) = 5%` **every time**. **Executed notional is a flat 5%; the `1/ATR` term never actually executes.** Per-trade $risk = `5%×stopFrac` = **0.04%–0.40%** of equity — the 1% risk cap never binds, and $risk is *higher* on wider (higher-vol) stops, i.e. mildly **anti**-vol-targeted in dollar terms.

So: **today it does NOT double-count** (because it isn't vol-scaling in execution at all — it's flat-notional). The double-count becomes real only **if caps are later loosened** (then `1/ATR` starts executing and adding `1/realized-vol` on top → `1/vol²`). And because OEC is already risk-adjusted on a 30-outcome sample, an explicit scaler mostly reshapes the $ distribution (Sharpe/drawdown), not expectancy.

**Decision: do not ship now** (one-variable rule — Loop 25 is mid-measurement; exits are frozen, ADR-006 §4.1). If pursued later, it must be **offline-validated first** and implemented as a **downscale-only throttle**, never pure inverse-vol.

---

## Consensus (all three)

- **Don't ship during Loop 25** — violates one-variable-per-loop; predict-before-measure; offline-validate-before-ship.
- **Never touch the frozen ATR exits** (ADR-006 §4.1).
- **Pure `1/realized-vol` is the wrong form.** As `realizedVol→0` (chop) the multiplier →∞ and slams the 5% cap; it shrinks size at capitulation lows (under-sizing the V-recovery) and scales up into the calm-before-a-spike.
- **OEC barely moves from sizing in a 30-trade sample.** With entries/exits fixed, sizing rescales each trade's $ PnL ~linearly (`newPnl ≈ oldPnl × newSize/oldSize`); it changes variance/Sharpe, not win rate or per-notional expectancy. It only adds *edge* if high realized vol predicts worse next-trade R for this bot — unproven.
- **Evidence is portfolio-level, not a single-bot proof.** TSMOM/AQR/Moreira-Muir vol-targeting lifts Sharpe by equalizing risk across *many* assets over *long* horizons; the benefit concentrates in **momentum/risk-assets** and is **negligible for** bonds/FX/commodities — and can produce *greater* drawdowns in some equity samples. Weak transfer to one small-N crypto paper bot.
- **Offline-validatable** (the genuine advantage over the cooldown question): reweight stored realized trades by a counterfactual size.

## Divergent views (the important one)

| Topic | Gemini | Claude (Explore) | Codex (xhigh) |
|---|---|---|---|
| Does it double-count **today**? | **Yes** — already `qty∝1/ATR`; explicit scaler ⇒ `1/vol²`; **strike from backlog** | Initially: yes, `qty∝1/ATR` (read `PositionSizer.kt:24` literally) | **No** — the 5% notional cap **always binds**, so executed size is flat 5%; `1/ATR` is masked; double-count is **latent**, triggered only if caps loosen |
| Recommendation | Abandon + remove from backlog | (folded into Codex's refinement) | **Premature/cosmetic**, not "never"; a downscale-only throttle is a legitimate *future*, offline-gated experiment |

**Reconciliation:** Codex is right and it's verifiable — the cap math (`1%/[0.8%,8%]` = 12.5–125% ≫ 5%) means execution is flat-5%-notional, so Gemini's "already double-counting, strike it" is correct about the *formula* but wrong about what *runs*. The accurate verdict is Codex's: **premature/Sharpe-cosmetic, latent double-count trap, downscale-only if ever.**

## Unique insights

- **Codex:** the at-stop risk today is only **0.04%–0.40%** of equity (not the nominal 1%), and is *larger* for higher-vol stops — so the system currently under-uses its risk budget and is mildly anti-vol-targeted in $ terms. If it survives offline replay, use `multiplier = clamp(targetVol/realizedVol, 0.50, 1.00)` (downscale-only, no scale-up, pre-registered **global** window, no per-symbol tuning, default off, full telemetry). Sharpe/Sortino/drawdown **aren't computable from stored data today** (`kpis.sql:74-75`) — a real gap for judging a Sharpe-oriented change.
- **Claude (code):** executed notional uses **availableBalance**, not total equity (`BybitTradeExecutorImpl.kt:197`); close-to-close realized vol **already exists** (`AnalysisContextBuilder.closeToCloseVolatility:217`) but is fed only to the AI as context, never to sizing; qty floors to lot-step (`InstrumentRegistry.formatQty`), so a downscaler risks tripping **min-notional**.
- **data-digger:** re-sizing replay is tractable from `decision_outcomes`(payload) ⨝ `decisions`(payload: `positionSizePercent`, `entryPrice`, `stopLossPrice`) + public klines via `bybitPublicKlineProvider` (no prod DB). **Four linearity-breakers:** (1) daily-3%/weekly-7% halts **censor** the trade set path-dependently (the main caveat — can't reconstruct counterfactually-blocked trades), (2) the 5%/1%/30% caps clip, (3) equity **compounding** path-dependence, (4) multi-symbol **concurrency** (it's *not* strictly one-at-a-time). Quantity isn't stored — back it out as `pnlAbsolute/(pnlPercent/100×entryPrice)`.

## Web evidence (external)

- Vol-targeting lifts equity Sharpe ~0.40→0.48–0.51; **negligible for bonds/FX/commodities**; benefit concentrated in **momentum**; can cause **greater drawdowns**; in calm 2009–2019 the unmanaged book won risk-adjusted.
- Crypto: vol-scaling generally raises Sharpe/Kelly/PnL **but raises Daily VaR and max drawdown** — mixed.
- Inverse-vol weighting: "slightly reduces returns, big drop in drawdown, higher Sharpe" — i.e. risk-shaping, not alpha.

---

## Recommendation & sequencing

1. **Now:** keep sizing as-is; do nothing (Loop 25 is the active variable).
2. **Correct the backlog framing:** item (a) is **not** "the #1 OOS-robust lever" for this bot — it's premature/Sharpe-cosmetic with a latent double-count trap, and current execution is flat-5%-notional. Demote it; don't strike it (Codex), but stop treating it as a likely win.
3. **Before any sizing work,** add the missing measurement: Sharpe/Sortino/max-drawdown KPIs (can't judge a risk-shaping change without them).
4. **If pursued after Loop 25:** offline re-sizing replay over stored outcomes + public klines, scoped to **cap-unbound sub-windows** (to dodge the halt-censoring caveat), paired vs the flat-5% incumbent. Ship only if it improves paired risk-adjusted PnL with no worse drawdown — as a **downscale-only** `clamp(targetVol/realizedVol, 0.5, 1.0)` throttle, ENV-gated, PAPER+DEMO, telemetry-rich.
5. **If it fails the replay,** the better lever is **entry restraint / trend-quality gating** (the other backlog item), not another sizing layer.

**Bottom line:** the challenge succeeded — vol-scaled sizing is *not* the slam-dunk the backlog implied. It's a minor, Sharpe-oriented, offline-gated, downscale-only candidate at best, sequenced after Loop 25 and after we can even measure Sharpe — and a double-count trap if anyone loosens the caps first.
