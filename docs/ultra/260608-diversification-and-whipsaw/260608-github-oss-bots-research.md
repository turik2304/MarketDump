# How do real OSS bots handle whipsaw? — GitHub research (2026-06-08)

Two live web/GitHub research arms (Claude general-purpose agents). Goal: ground the whipsaw decision in what *working* open-source bots and *real-money* LLM experiments actually do. Star counts pulled live 2026-06-08.

## Headline: real directional bots AVOID chop — they don't trade it
The single most common, battle-tested pattern across popular OSS trend bots is **(a) stop trading after a cluster of losses + (b) curate the universe so flat/choppy pairs never get a signal.** No popular trend bot ships a "detect range → flip to mean-reversion" mode. (Confirms all 3 prior deepthink rounds.)

## Freqtrade (51.2k★, dominant, actively maintained) — the battle-tested machinery
- **`protections` system = the direct answer to "8 stops in a row":**
  - **StoplossGuard** — *"stop trading if a certain amount of stoploss occurred within a certain time window"*; `only_per_pair:false` → **global consecutive-stops kill switch**. This is the 1:1 analog to our streak.
  - **CooldownPeriod** — *"don't enter a trade right after selling"* (the anti-whipsaw cooldown, done right: close-anchored).
  - **MaxDrawdown** — halt all entries if drawdown cap hit.
  - **LowProfitPairs** — lock pairs with poor recent profit.
- **Pairlist filters = the RIGHT way to "diversify":** `VolumePairList → AgeFilter → RangeStabilityFilter → VolatilityFilter`. **RangeStabilityFilter** literally *"remove[s] pairs which have a very low trading range and are therefore extremely difficult to trade with profit."* Real bots **curate** the universe (drop chop/dead pairs), they don't add random symbols.
- **Edge Positioning** — volatility/risk-based sizing: size = capital-at-risk ÷ stop%.
- **NostalgiaForInfinity** (3.3k★, the most-deployed real strategy): uses **neither ADX nor the protections block** — rolls its own **multi-timeframe momentum "global protections" entry-gate** + **stricter-than-default** RangeStability/Age pairlist curation. Serious operators avoid chop via MTF-momentum entry gate + aggressive universe curation.
- Jesse (8k★): example TrendSwingTrader enters only when EMA rising **AND ADX above threshold "to avoid ranging markets."** OctoBot (6k★): built-in ADX evaluator. Hummingbot (18.8k★): market-maker — *wants* chop (dynamic spreads); NOT analogous. Gekko/Zenbot: archived/dead.

## LLM trading bots — they mostly ignore regime, and the real-money evidence is a warning
- **Flagship LLM repos have NO regime/chop logic and don't even trade:** TauricResearch/TradingAgents (84.3k★, simulation only), virattt/ai-hedge-fund (59.9k★, *"the system does not actually make any trades"*). "Risk management" = a prompt persona.
- **The one serious analog: EthanAlgoX/LLM-TradeBot (280★, live, multi-provider LLM)** ships exactly the pattern we'd build: a deterministic **`RegimeDetector` (Trending/Choppy/Ranging via ADX) + confidence gating + a hard Risk-Audit VETO layer OUTSIDE the LLM consensus.** Closest public design to MarketDump's problem.
- **nof1.ai "Alpha Arena" (REAL MONEY, 6 frontier LLMs, crypto perps, $10k each):** **4/6 lost money** (GPT-5 −63%, Gemini, Grok, Claude all negative; only DeepSeek/Qwen profited). **All six had 25–30% win rates.** **Overtrading was the killer** (Gemini 238 trades / $1.3k fees vs Claude 38). Winners won on **risk discipline/restraint, NOT better forecasts.** → **Our 8-stop whipsaw is the canonical LLM-trading failure mode, not a fluke.** The model is "confident all the way down" — its own confidence won't save you.

## Regime detection — credible quants are skeptical
- **QuantConnect, "Rage Against the Regimes":** *"Regime-based trading is a form of overfitting… basically market timing."* Klawitter's backtests of HMMs, universe-switching, and VIX thresholds: **none performed meaningfully — the ONLY thing that helped was volatility-based bet-sizing**, not regime detection. Prefer conditioning features inside one adaptive model over discrete regime switches + a meta-classifier.
- Indicator filters, honest backtests: **Choppiness Index** has the cleanest published signal (filter carried real edge; flipping it cut avg trade 0.6%→0.17%) but says trend-vs-chop, not direction. Kaufman ER/KAMA promising but vendor-sourced. **Hurst lags + few trades + overfits.** ADX fixed-scale is unreliable.

## Synthesis → grounded recommendation (real OSS + real money + academia all agree)
1. **Loss-clustering circuit breaker + cooldown** (Freqtrade StoplossGuard + CooldownPeriod): after N stop-losses in a rolling window of cycles, **halt new entries for a cooldown**; never immediately re-enter a just-stopped symbol. Directly fixes the 8-stop streak AND the LLM-overtrading failure (nof1). Cheap, deterministic, code-side, ENV-gated. **The single most battle-tested fix.**
2. **Volatility-scaled position sizing** — the one lever that survived OOS testing everywhere (Klawitter, TSMOM/AQR, Freqtrade Edge, nof1 winners' restraint). Size down as realized vol/chop rises. Partially present (ATR-stop sizing); evaluate a true vol-target.
3. **Adaptive trend-quality / Choppiness entry gate** (complement, validate hard — overfit-prone): suppress entries when not trending, using already-computed `MarketStructure`. Choppiness Index = cleanest signal; do it adaptively, NOT a binary ADX gate.
4. **If ever multi-symbol: curate (RangeStabilityFilter-style), don't add** — exclude chop pairs, don't multiply correlated bets.
- **Rejected by the evidence:** regime-switch meta-classifier (overfit market-timing), random symbol diversification (false comfort), mean-reversion / trading-the-chop (a separate strategy class, not what trend bots do).
- **Architecture lesson (LLM-TradeBot):** add a deterministic gate/veto layer OUTSIDE the LLM consensus — MarketDump has none today (entries clear only confidence+consensus).

**Bottom line:** real bots handle whipsaw with **restraint mechanisms** — a consecutive-loss circuit breaker + cooldown, volatility-scaled sizing, and a trend-strength entry gate — plus universe *curation*, never random symbol-adding and never a bolted-on chop strategy. The real-money LLM evidence (nof1) says our exact failure is the textbook LLM pitfall, and the fix is discipline/restraint, not better forecasting.
