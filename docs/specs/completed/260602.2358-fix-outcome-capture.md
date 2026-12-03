# C.P0″ — Trustworthy outcome capture (closed-PnL side-match fix)

## Context
ATR exits are live in DEMO (C.P0′, `84702d9`). Two fresh ATR shorts (`f7f938f1` BTCUSDT, `7b9b4824` ETHUSDT) opened ~14:57 on 2026-06-02 and both **closed on the exchange** by ~16:14 — yet `decision_outcomes` is **empty**, both decisions stay `is_open=true`, and there is **no reconciler error**. Calibration (minOutcomes=50) can never start because zero outcomes are ever captured.

**Root cause (confirmed in code):** `OutcomeReconciliationWorker.reconcileDecision` (`OutcomeReconciliationWorker.kt:162-164`) matches a closed-PnL row to an open decision with:
```kotlin
candidates.filter { it.side == side && it.createdTime >= decision.timestamp }.minByOrNull { it.createdTime }
```
`side` is the decision's **open** side (SHORT). `ClosedTrade.side = BybitSide.toDirection(item.side)` over Bybit `/v5/position/closed-pnl` `side` (`BybitSideMapping`: `Buy→LONG`, `Sell→SHORT`). A short is **closed by BUYING**, so Bybit reports the **closing**-order side `"Buy"` → maps to LONG → `it.side == SHORT` is false → **every candidate is dropped** → no outcome, decision stays open until the 6h orphan path closes it with no row. The closed-PnL path was only ever exercised by unit-test fakes that set `side` to the *position* side, so CI stayed green while prod silently dropped 100% of outcomes.

Bybit docs are ambiguous on whether closed-pnl `side` is the opening or closing order (verified — undocumented). The fix must **not** rely on that field's semantics.

**Goal:** make outcome capture trustworthy and self-confirming on deploy. **Reconciler-capture only — no trading/exit behavior changes; ATR stays enabled.** Paper-only (`bybitMode=DEMO`).

## Why dropping the side gate is safe
`ClosedTrade.side` is used in **exactly one place** — the match filter. `writeOutcome` and `inferExitReason` use the **decision's** own side/entry/SL/TP, and `closedPnlUsd` is already position-signed (profit positive regardless of direction). The bot is one-position-per-symbol-side and `fetchClosedTrades` is per-symbol, so **symbol + close-time ordering** uniquely identify the close. The side field becomes diagnostic-only.

## The fix

### 1. Reconciler match — `app/.../OutcomeReconciliationWorker.kt`
- **Process open decisions oldest-first** and carry a **per-cycle "used closed-PnL row" set** so one close can't be claimed by multiple stale open decisions (this bot has had multiple same-symbol stale decisions). In `runCycle` (`:121`): add `.sortedBy { it.timestamp }`; create `val usedClosedTradeKeys = HashSet<String>()`; pass it into `reconcileDecision`.
- **Replace the match (`:162-164`)** with a `findClosedPnlMatch(decision, candidates, usedKeys)` helper that:
  - does **not** filter on `it.side`;
  - filters `it.updatedTime >= decision.timestamp - outcomeLookbackMinutesSlack` — the **close** time is unambiguously at/after the open, and the existing 1-min slack absorbs clock skew (it also makes the fetch `sinceMs`, today fetched-then-discarded, meaningful);
  - applies an **exclusive upper bound**: excludes `it.updatedTime >= nextOpenDecisionSameSymbol.timestamp` when a later same-symbol open decision exists. Oldest-first + the used-set stop *double* attribution; this stops *wrong* attribution — an older decision whose own close-row is missing must not steal a newer decision's close (Codex P1). One-way mode guarantees the next position opens only after the prior closed, so this bound cleanly isolates each decision's single close.
  - skips candidates whose key is already in `usedKeys`;
  - picks the **earliest `updatedTime`**;
  - **logs the match** at INFO (`decisionSide`, `closedPnlSide`, `closedPnl`, `updatedTime` — mapped `closedPnlSide=LONG` against `decisionSide=SHORT` is the self-confirming smoking gun on deploy), and **WARN on no-match-despite-candidates** (the current silent-failure signature, so any future mismatch is debuggable).
- On a non-null match: add its key to `usedKeys`, then the **unchanged** zero-equity defer + `writeOutcome`.
- **De-dupe key helper:** `trade.orderId ?: "${symbol}:${createdTime}:${updatedTime}:${closedPnlUsd}:${closedSize}:${avgEntryPrice}:${avgExitPrice}"` — orderId is always present from Bybit; the richer fallback (Codex P2) only matters for test/non-Bybit data.
- **Untouched (C.P0′ safety preserved):** crash-recovery short-circuit; `fetchClosedTrades` throws→defer; live-position grace match; live-orphan `ORPHAN_STILL_OPEN` (no close); true-orphan `markClosed`-no-outcome; `getOpenPositionsOrNull` null→skip; zero-equity defer.

### 2. `ClosedTrade` + executor mapping
- **`core/.../model/ClosedTrade.kt`:** add `val orderId: String? = null` (nullable + default so existing constructors and any serialization-decode path are unaffected — Codex P1) as the stable de-dupe key. Update the doc comment to note `side` is the exchange-reported (possibly *closing*-order) side, not a reliable position side. No DB schema impact (`ClosedTrade` is not persisted as its own table).
- **`bybit/.../BybitTradeExecutorImpl.kt` `fetchClosedTrades` (`:134-159`):** map `orderId = item.orderId` (already a required `@SerialName("orderId") String` on `BybitClosedPnlItem` — **no DTO change, no new wire contract**); add one compact diagnostic log of fetched rows (count + raw `item.side`/created/updated/pnl/size) so the raw `"Buy"` is visible at the source.

### 3. Tests — `app/.../OutcomeReconciliationWorkerTest.kt`
Add an `openShort()` helper (mirrors `openLong()`), then regressions:
- **closing-side SHORT:** `OpenShort` + closed-PnL `side = LONG` (Bybit `"Buy"`) → outcome IS recorded (the exact prod bug).
- **closing-side LONG:** `OpenLong` + closed-PnL `side = SHORT` (`"Sell"`) → outcome IS recorded.
- **updatedTime match:** a trade with `createdTime < decision.timestamp` but `updatedTime > decision.timestamp` still matches.
- **de-dupe:** two stale same-symbol `OpenLong` decisions + two closed-PnL rows (distinct `orderId`/pnl) → **two distinct** outcomes, oldest decision ↔ earliest close (no double-attribution).
Existing tests are unaffected (their fakes set `side` = position side; with the gate removed they still match on symbol+updatedTime).

## Constraints
Paper-only (`bybitMode=DEMO`); **`exitAtrEnabled` stays TRUE** (do not touch exits); preserve all C.P0′ confirmed-reads/defer/never-fabricate guarantees; **no DB schema change**, **no new config**, **no new EventType**, **no new Bybit wire DTO**; strict-DTO contract honored (`BybitClosedPnlItem.orderId` already required — only the internal `ClosedTrade` model gains a nullable field).

## Verification
- `./gradlew :core:test :strategy:test :app:test` green — especially the new closing-side and de-dupe regressions in `OutcomeReconciliationWorkerTest`.
- After deploy to main (DEMO): the INFO match log shows `closedPnlSide=LONG` for a closed short, confirming the root cause; new ATR trades capture **real** `decision_outcomes` (non-zero pnl, correct `exit_reason`); outcomes accrue toward `minOutcomes=50`.
- **Retro-capture of `f7f938f1` / `7b9b4824`:** as of 20:50 UTC both are `is_open=true`, but their 6h orphan window expires ~20:57–20:58, so the *live* (buggy) C.P0′ reconciler will `markClosed` them with no outcome before C.P0″ can deploy. Bybit retains closed-pnl 7d, so once C.P0″ is live, a one-off **operator-gated** writable `UPDATE decisions SET is_open=true WHERE id IN (…)` re-arms them and the fixed reconciler captures them retroactively. The upper-bound match makes this safe even if newer BTC/ETH positions exist by then.

## Out of scope (operator-gated, not this loop)
- **Reopen the 2 aged-out decisions** post-deploy (writable psql) → retroactive capture (above).
- Auto-flatten of stale positions; pagination of `fetchClosedTrades` (`limit=50`, fine at current cadence); hedge-mode multi-position matching.
