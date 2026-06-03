# C.P0‴ — Never terminal-orphan a decision whose position is still live

## Context
C.P0″ fixed outcome *capture* (closed-PnL side match) and is confirmed working — 4 real outcomes captured. But the **overnight double-check surfaced a separate, pre-existing C.P0′ bug**: the orphan reconciler **terminal-closed a decision whose exchange position is still LIVE**.

**Confirmed live (2026-06-03):** decision `fd8005ed` (ETHUSDT OPEN_SHORT, opened 23:04) hit `markOrphanClosedNoOutcome` at its 6h mark ("no closed-pnl match and **no live position**") — while `PositionReconciler` logged **"2 exchange positions" the whole time**. Reopening it (`is_open=true`) **re-orphaned it deterministically on the next cycle** (not a transient read). DB shows the divergence: **2 live exchange positions, 1 open decision** → one untracked live ETH short.

**Root cause** — `OutcomeReconciliationWorker.reconcileDecision` live-match (`OutcomeReconciliationWorker.kt:186-189`):
```kotlin
val live = livePositions.firstOrNull { pos ->
    pos.symbol == symbol && pos.side == side &&
        (pos.openedAt == null || pos.openedAt!! >= graceFloor)   // graceFloor = decision.ts − 10min
}
```
The `openedAt >= graceFloor` clause is **attribution-grade** ("the fill lands a few seconds *after* the decision") and wrongly **excludes an *older* live position**: `fd8005ed`'s OPEN_SHORT *added to a pre-existing aggregated one-way ETH position* whose `createdTime` predates `decision.ts − 10min`. So `live == null` despite a live position → the true-orphan path fires and `markClosed`-no-outcome a **live** decision — defeating C.P0′'s "never orphan a live position" guarantee, leaving the position untracked (its eventual close captures nothing; it also blocks new same-symbol trades via `same_direction`).

**Goal:** the terminal-orphan close must **never** fire while a live position of the decision's symbol+side exists. Reconciler-capture only; ATR/exits untouched; paper (DEMO).

## The fix — `app/.../OutcomeReconciliationWorker.kt`
The `openedAt` grace is the wrong criterion for the *terminal-close safety guard*. For "is it safe to terminal-orphan?", the only question is **"is any position of this symbol+side live?"** — `openedAt` is irrelevant (closed-PnL-first already runs *before* this and records any real close, so reaching this point means there is no close).

Keep the existing **attribution** match (grace) AND add a broader **symbol+side** check, combined for the guard (reconciled with Codex — keeps the grace/config used and makes one-way aggregation *observable*):
```kotlin
val graceFloor = decision.timestamp - config.outcomePositionMatchGraceMinutes.minutes
val attributableLive = livePositions.firstOrNull { pos ->
    pos.symbol == symbol && pos.side == side &&
        (pos.openedAt == null || pos.openedAt!! >= graceFloor)
}
// C.P0‴: a live position of this symbol+side is NEVER a true orphan, even if it opened BEFORE the attribution
// grace (e.g. this decision ADDED to a pre-existing aggregated one-way position). closed-PnL-first already
// recorded any real close, so reaching here means no close — a live position ⇒ keep open, never terminal-close.
val sameSymbolSideLive = livePositions.firstOrNull { it.symbol == symbol && it.side == side }
val liveForTerminalGuard = attributableLive ?: sameSymbolSideLive
...
if (liveForTerminalGuard != null) {
    if (pastOrphanWindow) emitStillOpenOnce(decision, aggregatedOlderPosition = (attributableLive == null))
    return
}
// (4) TRUE ORPHAN — no closed-pnl AND no live position of this symbol+side (both reads confirmed).
if (pastOrphanWindow) markOrphanClosedNoOutcome(decision)
```
- `emitStillOpenOnce` gains an optional `aggregatedOlderPosition: Boolean = false` so its (already per-decision-throttled) `ORPHAN_STILL_OPEN` log/telemetry notes when the live position pre-dates the attribution grace — i.e. the aggregation case — without per-cycle spam. **Telemetry `attrs` is `Map<String,String>`** (Codex P1) — serialize the flag as `aggregatedOlderPosition.toString()`, not a raw Boolean.
- `graceFloor`/`outcomePositionMatchGraceMinutes` **stay used** (attribution path) → no dead config.
- **Untouched:** closed-PnL-first match (C.P0″), crash-recovery, throw→defer, `getOpenPositionsOrNull` null→skip, zero-equity defer, never-fabricate, `markOrphanClosedNoOutcome` body + telemetry.

## Tests — `app/.../OutcomeReconciliationWorkerTest.kt`
Add **two** regressions:
1. **fd8005ed repro:** a decision **past** the orphan window, **no** closed trade, but a **live same-symbol-side position whose `openedAt` is BEFORE `decision.timestamp − grace`** → must **NOT** be terminal-closed (outcomes empty, `closedIds` empty, stays open). The existing `live position still open past the orphan window is left open` test uses `openedAt = decision.ts + 5s` (passes the old grace); this new one uses `openedAt = decision.ts − 1h` (older/aggregated) — which the OLD code wrongly orphans and the fix keeps open.
2. **Opposite-side stays a true orphan (Codex P2):** an OPEN_SHORT decision past the window, no closed trade, with a live **same-symbol but OPPOSITE-side** position (e.g. ETHUSDT **LONG**) → must **still** `markClosed`-no-outcome. Guards against a future accidental symbol-only guard (the check is symbol **AND** side).

All existing tests stay green (the symbol+side check is a superset of the old grace match for the keep-open paths; the true-orphan tests use no live position, so they still terminal-close).

## Out of scope (flag — decide in plan/review)
- **One-way position AGGREGATION:** multiple same-symbol-side OPEN decisions merge into ONE Bybit position (one `createdTime`); closed-pnl partial-close rows attribute by `updatedTime`. This strains the one-decision↔one-outcome model (it's *why* `fd8005ed` had no own position). The guard fix stops the wrong terminal-close but does not resolve attribution under aggregation. **Propose: defer** (separate, larger loop) — needs design (e.g. size-aware/qty attribution, or block same-direction adds at decision time).
- **N-consecutive-confirmed-empty reads** before any terminal close (defense vs a transient empty/partial position read — a *different* failure mode than the confirmed openedAt bug). **Propose: defer** — the symbol+side guard already makes terminal-close fire only on a genuinely flat symbol+side; per-decision cross-cycle counters add state for a hypothetical not-yet-observed case.

## Constraints
Paper-only (DEMO); reconciler-only (no trading/exit/closed-pnl-match change); preserve all C.P0′/C.P0″ guarantees; no DB schema change; no new config; honor strict-DTO (no DTO touched).

## Verification
- `./gradlew :core:test :strategy:test :app:test` green — esp. the new older-live-position regression + all existing reconciler tests.
- After deploy (DEMO): **reopen `fd8005ed`** (writable `UPDATE decisions SET is_open=true`) → it stays **OPEN** (`ORPHAN_STILL_OPEN`, not re-orphaned) while the ETH position is live → when the position actually closes, a **real `decision_outcome`** is captured (closed-PnL-first). Confirm via logs (`STILL OPEN` instead of `Orphan decision … marked closed`) + `decision_outcomes`.
