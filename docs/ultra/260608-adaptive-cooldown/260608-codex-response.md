# Codex (`--effort xhigh`) — raw response

> Workspace was mounted read-only for the provider, so it could not write its own files; captured here verbatim.

I used the subagents and completed the research, but I could not write the requested files because the workspace is mounted read-only. The `apply_patch` write was rejected by sandbox policy, so the three `docs/ultra/260608-adaptive-cooldown/260608-codex-*.md` files were not created.

**Bottom Line**
Do **not** make Loop 25 adaptive now, and do **not** let the AI choose cooldown duration.

Loop 25 was just enabled and has zero post-enable outcomes. Changing fixed cooldown into adaptive cooldown now would invalidate the experiment. The correct sequence is: measure fixed cooldown first, then test adaptive as a separate loop against the fixed incumbent.

**Code Grounding**
- Fixed duration is centralized in AntiWhipsawRestraint.kt:52: `cycle`, `lookback`, `cooldown`.
- Per-symbol cooldown is close-anchored from STOP_LOSS outcomes at AntiWhipsawRestraint.kt:69.
- Global halt expiry is `clusterTail.closedAt + cooldown` at AntiWhipsawRestraint.kt:122.
- `FallbackStateRegistry.activate(trigger, durationMs)` already supports arbitrary millis at FallbackStateRegistry.kt:55, so adaptive duration is architecturally cheap.
- Opens are blocked while closes remain allowed: DecisionEngineImpl.kt:236, RiskManagerImpl.kt:218.
- Current loop state explicitly says Loop 25 is measuring fixed cooldown for about two weeks: current.md:5.

**AI-Driven Cooldown** — Reject as live control.
The breaker is a deterministic governor because the LLM stack overtraded chop. Letting the same LLM choose its own lockout creates a self-regulation paradox. It also adds non-determinism, cost, latency, action bias, and destroys OEC attribution. The nof1/Alpha Arena evidence points the same way: four of six LLMs lost money, win rates were around 25-30%, and overtrading/fees were cited as major PnL drag. AI is defensible only as shadow/advisory metadata, never as the actuator. It must not clear or shorten an active protection.

**Deterministic Adaptive Ranking**
1. Fixed cooldown now: best because it preserves the active experiment.
2. Future capped exponential backoff: best adaptive candidate (repeated STOP_LOSS cluster doubles cooldown, capped by max). Matches circuit-breaker/backoff practice.
3. Volatility/ATR-scaled cooldown: weaker. Volatility is better suited to position sizing than wait duration (Moreira & Muir: reduce exposure in high vol, not necessarily wait longer).
4. Regime/Choppiness-scaled cooldown: premature. `MarketRegime` is not a validated live classifier here, and this would add a second variable.
5. Condition-based resume: elegant but actually a new market-state model, not a cooldown tweak.
6. AI duration: reject.

**If Adaptive Later** — deterministic `loss_backoff` only, behind a new mode:
- `MARKETDUMP_ANTI_WHIPSAW_COOLDOWN_MODE=fixed|loss_backoff`, default `fixed`
- `MARKETDUMP_ANTI_WHIPSAW_MAX_COOLDOWN_CYCLES`
- `MARKETDUMP_ANTI_WHIPSAW_BACKOFF_MULTIPLIER`

Key rules: query history using `lookback + maxCooldown`, not fixed cooldown; never shorten an active `LOSS_CLUSTERING` halt while enabled; allow same-anchor extension if computed expiry is later; do not add fields to `DecisionOutcome` (use telemetry attrs); if consecutive-loss semantics are used, query all outcomes via `findSince`, not only `stopLossesSince`, because wins must reset the streak.

**Sequencing**
1. Run fixed Loop 25 unchanged.
2. Measure OEC, STOP_LOSS cluster recurrence, max consecutive stops, blocked-open count, missed-winner OPE, and post-expiry re-loss rate.
3. Require at least 50 post-Loop25 outcomes or 30+ blocked opportunities with forward OPE before adaptive work.
4. Build a paired decision-stream replay. Public klines alone are insufficient because cooldowns gate entries, not exits.
5. Promote adaptive only if it beats fixed on paired net-R with CI lower bound above zero and no worse drawdown/cluster recurrence.

Sources used: Freqtrade protections docs, AWS Reliability Pillar, NBER Volatility Managed Portfolios, AQR Trends Everywhere, Protos nof1 coverage.
