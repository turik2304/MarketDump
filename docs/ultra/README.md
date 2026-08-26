# docs/ultra — research archive (point-in-time; NOT current truth)

Each retained `YYMMDD-slug/` is a point-in-time `/deepthink --ultra` investigation. Raw provider responses preserve brainstorming and a synthesis records that round's reconciliation; neither is an experiment decision.

**These files are frequently SUPERSEDED.** The experiment ledger (`docs/ops/loop/ledger.md`) is authoritative for what was actually kept, reverted, or rejected, and `docs/ops/loop/current.md` is authoritative for the current action. Before citing anything here as current, confirm it against both. When research and the ledger disagree, the ledger wins.

## Retention policy

Raw research is optional supporting material, not a dependency of the operating loop. Once its durable claims are present in the ledger and later registered experiments have settled them, an untracked dump may be removed instead of being committed. If an older ledger entry names a now-absent ultra path, follow the loop entries identified below; the missing dump is not an open experiment.

The following untracked bundles were read in full and retired on 2026-08-26:

| Removed bundle | Canonical disposition |
| --- | --- |
| `260609-can-theory-of-the-game-be-useful-for-our` | Loop 35 ran the proposed anti-Condorcet/provider-independence audit and retired correlation discount, Surprisingly Popular, and provider-trust tuning. Loop 36's full candidate-set replay confirmed that aggregation stays retired. |
| `260609-lets-challenge-how-we-can-use-quantum-com` | Quantum optimization, QML, simulation, and randomness offered no relevant advantage for this paper-trading system. Post-quantum cryptography remains a generic infrastructure watch topic, not a loop experiment or current action. |
| `260613-is-our-engine-real-profitable-or-utopia` | Its “no demonstrated alpha; test luck, beta, costs, and restraint” diagnosis became Loops 29 and 35–38. The later Gate B and terminal Gate B2 results are the authoritative outcome for the trend family. |
| `260614-orthodox-ways-to-earn-with-system` | Selling the evaluation harness was permanently rejected by the operator in Loop 37. Loop 38 removed the AI/Santiment cost burn. Funding/basis carry was never adopted and would require a separately registered strategy family. |
| `260615-challenge-loop-33-rag-discount-rejected` | Loop 33 adopted the corrected take-everything comparator and exhausted same-direction memory as an entry gate. Loop 34 tested the derived signed-trend idea; Gate B and Gate B2 later closed that trend family. |

## Known supersessions (always re-check the ledger for the latest)

- **Volatility-scaled sizing:** `260608-diversification-and-whipsaw` calls it the “#1 OOS-robust lever.” **Superseded** — `260608-challenge-vol-scaled-sizing` demoted it because ATR stops plus the 5% notional cap already produced flat notional; another scaler would double-count the same signal. See Loop 25's OBSERVE addendum.
- **Adaptive trend-quality / Choppiness entry gate:** earlier 260608 rounds framed it as the lead next lever. **Rejected** by the 2026-06-09 look-ahead-safe ER/Choppiness pre-check: CI/ER did not discriminate the 0/9 whipsaw losers from winners (AUC ≤0.625 on every axis; `CI>61.8` never fired). The reproducibility artifact is `scripts/erchop_precheck.py`; the tracked `:app:decisionReplay` implementation and parity result are authoritative in Loops 25–26.
- **RAG memory and trend alignment:** RAG same-direction veto/discount was exhausted in Loops 32–33. The subsequent trend-alignment lead looked promising in Loop 34 but failed registered Gate B and terminal Gate B2. It is not an active candidate; see `current.md` for the next action.
