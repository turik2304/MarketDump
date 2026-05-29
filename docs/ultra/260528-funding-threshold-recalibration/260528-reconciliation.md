# Funding-threshold recalibration — 3-way reconciliation (260528)

Question: after `funding_rate_busd` (8h) → `total_funding_rates_aggregated_per_asset` (5m) and `open_interest` → `total_open_interest`, do the hardcoded funding thresholds in `CompositeSignalDetector` (`> 0.0005` FOMO_TOP, `< -0.0003` DERIVATIVE_SQUEEZE) need recalibration?

Perspectives: Claude (self + data-digger), Codex (high-effort), Gemini.

## Consensus (all four agree)

1. **Recalibration/validation IS needed** — verdict unanimous.
2. **Root cause is NOT an 8h→5m scale change.** `interval` is sampling/bucketing granularity, not a rescale; the value stays a decimal per-8h funding rate (e.g. `0.0001` = 0.01%). (Codex cites Santiment fetching-metrics docs; Gemini + Claude concur. The data-digger flagged it as unprovable-from-code, now resolved by the docs.)
3. **The real reason: a metric semantic break + dead old metric.** `funding_rate_busd` was Binance/BUSD-specific; Paxos halted BUSD issuance 2023-02-21 and Binance phased BUSD perps out through late 2023, so the old feed was almost certainly empty for BTC/ETH. With `lastOrNull()?.value ?: return null` and **no logging**, FOMO_TOP and DERIVATIVE_SQUEEZE silently never fired — the thresholds were never validated against live data.
4. **The numbers 0.0005 / -0.0003 are plausible, not obviously wrong** — 0.05% and -0.03% per 8h are realistic "elevated funding" levels (baseline ~0.01%/8h). Treat as provisional guardrails, not validated values.
5. **Preferred fix: data-driven sigma thresholding** via the existing `StatisticsCalculator.calculate(...).sigmaDeviation`, consistent with the whale/distribution signals. 5m/1d ≈ 288 points easily clears the ≥3-point minimum.

## Divergent / unique points

| Topic | Claude | Codex | Gemini |
|---|---|---|---|
| Scale changed by 8h→5m? | No (domain) | No (docs-cited) | No |
| Aggregate variance | smoother | smoother | **lower variance ⇒ absolutes may rarely fire even now** |
| Cross-frequency batch bug | not raised | **flagged: detector batch may lack 4h/daily deps** | not raised |
| Concrete sigma values | ~±2σ + sign guard | sigma + keep absolute as guardrail | ±2.0σ (code provided) |

**Codex's unique finding (worth separate investigation):** `SantimentCollectorImpl` passes only the current poll batch to detection and may not merge cached history. Funding is HOURLY but `mvrv_usd`/`exchange_balance` deps are FOUR_HOURLY/DAILY — so on an hourly funding poll, `hasRequiredMetrics` may fail because the slower metrics aren't co-present, preventing these signals from firing **regardless of thresholds**. (`SantimentCollectorImpl.kt:65-76`) — verify before trusting any threshold work.

## Synthesized recommendation

1. **Don't hand-pick new absolute numbers now.** Keep `0.0005`/`-0.0003` as provisional guardrails.
2. **Switch funding to sigma + a sign guard** (refinement over the pure-sigma suggestions): FOMO requires `funding > 0 && sigmaDeviation > ~2.0`; squeeze requires `funding < 0 && sigmaDeviation < ~-2.0`. The sign guard prevents a z-score spike in the wrong direction from misfiring. This self-calibrates to the aggregate's lower variance and sidesteps the absolute-scale question.
3. **Observe first.** Vendor + Santiment data now log; capture real `total_funding_rates_aggregated_per_asset` values for ~2-4 weeks, confirm distribution + hit rates, then finalize the sigma multiplier.
4. **Investigate the batch-only / cross-frequency dependency concern** (Codex) — potentially higher impact than the threshold itself.

Net: recalibration needed = **yes**; method = **make it data-driven (sigma + sign guard)**, validated against observed live data; not an immediate numeric guess.

## FOLLOW-UP (confirmed): cross-frequency batch bug — higher priority than thresholds

Investigated Codex's concern directly. CONFIRMED and broader than funding.

- `MetricPoller.pollOnce(frequency)` polls only `metricsByFrequency(frequency)` and calls `onMetricsReceived` with just that batch (`MetricPoller.kt:66-127`); each frequency runs in its own coroutine (`:30-37`).
- `SantimentCollectorImpl.onMetricsReceived` builds `metricsMap` from that single batch and calls `detect()` — no merge with cached other-frequency metrics (`SantimentCollectorImpl.kt:75-76`). Detector has no cache access.
- `hasRequiredMetrics` therefore can only pass when ALL of a signal's deps are polled at the same frequency.

Result — signals whose deps span frequencies can NEVER fire:
- ✅ WHALE_ACCUMULATION, CAPITULATION_BOTTOM (all deps FOUR_HOURLY-resident)
- ❌ DISTRIBUTION_EXIT (age_consumed DAILY + mvrv_usd 4H)
- ❌ FOMO_TOP (funding HOURLY + mvrv_usd 4H)
- ❌ DERIVATIVE_SQUEEZE (funding/OI HOURLY + exchange_balance 4H)
- ❌ HEALTHY_TREND (dev_activity DAILY + others 4H)

Compounding: `MetricCache` TTL keys off data interval, so `5m` metrics get a 4-min TTL (`MetricCache.kt:46-47`), evicted ~12 min after each hourly poll → a naive merge-from-cache fix wouldn't reliably surface funding/OI. TTL should track poll cadence, not raw interval.

Implication: fix detection-input assembly (per-slug latest-value-per-metric snapshot, poll-aligned freshness) BEFORE/with any funding sigma change. The funding threshold work is moot for FOMO_TOP/DERIVATIVE_SQUEEZE until this lands.
