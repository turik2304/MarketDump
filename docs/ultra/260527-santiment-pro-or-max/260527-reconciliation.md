# Ultra DeepThink — Santiment Plan Decision

Date: 2026-05-27 · Session: af811b15

## TL;DR

**Start on Sanbase Max ($249/mo). Add call-counter telemetry. Upgrade to Business Max ($999) only if actual usage in the 30-day paper run exceeds 70K calls/month or any 429s land.**

This is a hedge against Codex's quota concern, paid for by the Phase 3c telemetry we just shipped, and aligned with ADR-002's "downgrade if not value-add after 90 days" gate.

## The naming confusion in the question

The user's question was "Pro ($249) vs Max ($999)". Santiment's current public tiers are:

| Plan name | Price | Calls/mo | Calls/hr | Calls/min | History | Restricted-metric realtime |
|---|---|---|---|---|---|---|
| Free | $0 | 1,000 | 500 | 100 | 1y w/ 30-day lag | 30-day lag |
| Sanbase Pro | $49/mo | 5,000 | 1,000 | 100 | 1y w/ 30-day lag | 30-day lag |
| **Sanbase Max** | **$249/mo** | **80,000** | **4,000** | **100** | **2y** | **No lag** |
| Business Pro | $420/mo | 600,000 | 30,000 | 600 | 2y | No lag |
| **Business Max** | **$999/mo** | **1,200,000** | **60,000** | **1,200** | **Full** | **No lag** |
| Enterprise | custom | custom | custom | custom | custom | custom |

So the user's "Pro" = **Sanbase Max** ($249); the user's "Max" = **Business Max** ($999). Sanbase Pro ($49) is a non-starter — 30-day lag on every restricted metric (whale, exchange-flow, MVRV) makes our signals useless.

## Actual usage from the code

`santiment/.../metric/MetricRegistry.kt`: 8 assets (2 Tier-1, 6 Tier-2), 43 metric definitions across HOURLY / FOUR_HOURLY / DAILY pollers.

Per Santiment rate-limits doc: **each GraphQL alias counts as a separate API call**. Batching saves HTTP overhead, not quota.

```
HOURLY:    9 metrics × 8 assets × 24 polls/day = 1,728 calls/day
4-HOURLY: 17 metrics × 8 assets ×  6 polls/day =   816 calls/day
DAILY:    Tier-1 17 × 2 + Tier-2 9 × 6        =    88 calls/day
                                       Total  = 2,632 calls/day
                                  per 30 days = 78,960 calls/mo
```

That's **98.7% of Sanbase Max's 80K cap**. Tight.

## Three-way analysis

| Aspect | Codex | Gemini | Claude (me) |
|---|---|---|---|
| Recommendation | **Business Max $999** | Sanbase Max $249 | Sanbase Max $249 (with upgrade trigger) |
| Calls/month estimate | 78,960 ✅ | 14,880 ❌ | 78,960 ✅ |
| Call-counting model | per-alias ✅ | per-HTTP-request ❌ | per-alias ✅ |
| 30-day lag is fatal for Pro | ✅ | implied | ✅ |
| Restart-burst risk | flagged | dismissed | quantified (≤3K calls / 10 restarts) |
| Slug normalization gap flagged | ✅ unique find | ❌ | ❌ — verify |

### Where Gemini is wrong

Gemini computed 15K calls/month assuming "batching = 1 call." Santiment's docs explicitly say otherwise ([rate-limits page](https://academy.santiment.net/sanapi/rate-limits/)): an HTTP POST with N aliases counts as N calls. Gemini's quota-headroom argument collapses once you correct the math.

### Where Codex is right

- Call-counting math: per-alias. ✅
- $249 plan headroom: 1.3% (80K − 78,960 = 1,040 calls/mo). One outage-recovery resync, a few extra restarts, or a future metric addition tips it over.
- Hits the 429 ceiling = degraded run for the last days of the 30-day window.

### Where Codex is over-cautious

- Phase 3c telemetry (just shipped) gives us a live call-counter we don't currently have wired up. We don't need to pay 4× insurance — we need to measure and react.
- Restart-burst exposure is real but small. Each cold-start does ~296 calls (one full cycle of all 3 frequencies). 10 restarts = ~3K calls. Even with that, 78,960 + 3,000 = 81,960 — slightly over, not catastrophic.
- ADR-002 explicitly says "if Santiment doesn't improve Sharpe by >0.2 vs baseline after 90 days, downgrade." Spending $999/mo × 3 = $3K **before** we know the data is worth it is exactly what the ADR warns against.

### Where Codex found a sleeper bug worth verifying

> "Santiment emits symbols as slugs like `bitcoin`, while the analysis loop queries `BTCUSDT`. Fix slug-to-trading-symbol normalization before starting the 30-day clock, otherwise the run may not actually validate Santiment's trading value."

This is a separate finding that doesn't affect the plan choice but **must be verified before the 30-day clock starts** — otherwise we'd be paying for data the strategy can't correlate.

## Synthesized recommendation

**Sanbase Max ($249/mo)** — with three concrete safeguards:

1. **Wire a Santiment call-counter into Phase 3c telemetry.**
   - `SantimentGraphQlClient` reads `x-ratelimit-remaining-month` from response headers after each query.
   - Emit a `SANTIMENT_QUOTA_PRESSURE` telemetry event when remaining < 10K (12.5% headroom).
   - Emit `SANTIMENT_QUOTA_EXHAUSTED` (severity ERROR) on the first 429.

2. **Set a soft-degrade trigger at 70K/month.**
   - When the monthly counter hits 70K, `MetricPoller` switches HOURLY metrics to FOUR_HOURLY for the rest of the month. Cuts HOURLY load by 75% (1,728 → 432/day). Buys 7+ days of headroom.
   - This is a 5-line code change; cheaper than $750/mo.

3. **Decision gate at day 14 of the paper run.**
   - Check telemetry: trending toward >75K calls/mo? → upgrade to Business Max for the next month, no harm done.
   - On track for ≤70K? → stay on Sanbase Max through the full ADR-002 90-day gate.

**Net cost:** $249 for month 1, with a known upgrade path to $999 if data demands it. Expected savings if usage stays on track: $750 × 3 months = **$2,250 saved** during the validation window.

## What to do before the 30-day clock starts

| Action | Reason | Effort |
|---|---|---|
| Verify Santiment slug ↔ trading-symbol mapping | Codex's finding — strategy may not currently use Santiment data | 30 min Read |
| Subscribe to Sanbase Max ($249) | The plan | 5 min |
| Add `Santiment-Call-Counter` telemetry | Phase 3c-extension; ~30 LoC | 1 hour |
| Add soft-degrade trigger | One conditional in `MetricPoller.pollOnce` | 30 min |
| Confirm ADR-002 update on price | ADRs say "$399/mo Business Max" — Santiment raised to $999 since then | 10 min edit |

## Sources

- [Santiment pricing page](https://app.santiment.net/pricing)
- [Santiment API plans](https://academy.santiment.net/products-and-plans/sanapi-plans/)
- [Santiment rate-limit accounting](https://academy.santiment.net/sanapi/rate-limits/)
- Codex thread `019e67c9-c368-71e3-8646-5343e0b4b77c`
- Gemini thread `d402dabd-94cf-4221-ac0f-c3d22df89619`
- Project files: `santiment/.../metric/MetricRegistry.kt`, `santiment/.../client/SantimentGraphQlClient.kt`, `santiment/.../metric/MetricPoller.kt`, `docs/adr/002-santiment-integration.md`
