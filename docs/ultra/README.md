# docs/ultra — research archive (point-in-time; NOT current truth)

Each `YYMMDD-slug/` is one `/deepthink --ultra` investigation: `*-synthesis.md` is the distilled 3-way reconciliation (Codex + Gemini + Claude); `*-{codex,gemini}-response.md` are the raw provider dumps.

**These are point-in-time and frequently SUPERSEDED** — they capture what we thought on a given date, not the current decision. **The experiment ledger (`docs/ops/loop/ledger.md`) is authoritative** for what was actually kept, reverted, or rejected. Before citing anything here as current, confirm it against the ledger + `current.md`. When research and the ledger disagree, the ledger wins.

## Known supersessions (always re-check the ledger for the latest)
- **Volatility-scaled sizing:** `260608-diversification-and-whipsaw` calls it the "#1 OOS-robust lever." **Superseded** — `260608-challenge-vol-scaled-sizing` DEMOTED it (already implicit via the ATR stop but masked by the 5% notional cap → flat-notional; an explicit scaler is a latent double-count / Sharpe-cosmetic). See ledger → Loop 25 OBSERVE addendum.
- **Adaptive trend-quality / Choppiness entry gate:** earlier 260608 rounds framed it as the lead next lever. **Superseded** — `260608-challenge-trend-quality-gate` DEMOTED it to a secondary, offline-first candidate (redundant with the `MarketStructure` the LLMs already see, starves the 50-outcome flywheel, overfit-prone at N=30). **RAG memory (C.P1) is the current lead lever.** See ledger → Loop 25 OBSERVE addendum.
