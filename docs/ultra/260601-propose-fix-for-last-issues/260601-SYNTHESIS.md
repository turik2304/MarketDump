# Ultra DeepThink — Synthesis (Codex + Gemini + Claude)
**Question:** propose a fix for the "last issues" (signal-quality root cause + Santiment 429 + Bybit 10002 hardening). Advisory only — not yet implemented.

## Consensus (all 3 agree — highest confidence)
1. **Root cause = AI context starvation.** `AnalysisCycleWorker.kt:214` `findRecent(symbol, limit=200)` → ~2 min of raw ticks; `AnalysisContext` (`AnalysisResult.kt:47`) has only `recentEvents` (no candle/structure fields); `AiPromptBuilder` JSON-dumps the whole context. Providers correctly return NEUTRAL → no consensus → 0 trades. The gate (B.P1) and OPE (B.P0′) are downstream symptoms, not the cause.
2. **Fix = on-demand multi-TF REST klines via a new core port** backed by `BybitRestClient.getKlines` (`:78`; client is `internal` `:42`), bound in `BybitModule` like the existing internal→core ports (`BybitModule.kt:83`). **On-demand REST, NOT DB ingestion/persistence** (no migration, correct at cold start, just a market snapshot at analysis time).
3. **Enrich `AnalysisContext`** with candles/structure (strict-DTO, additive), **curate `recentEvents`** (drop the 200-tick dump → small per-type windows).
4. **Token budget improves:** today ~15–25k tokens/symbol/provider of low-signal noise → proposed ~6–14k, denser. Net cheaper.
5. **Santiment 429:** global `Retry-After` backoff (currently the poller aborts blindly, no global pause) AND stop letting stale data mute the bot. Continue evaluating on last-good metrics.
6. **Bybit 10002:** catch `code==10002` in `privateGet/privatePost` → force `syncServerTime()` (bypass the 5-min throttle) → retry once. Safe for `createOrder` because 10002 is a Bybit-gateway pre-execution rejection (no double-order risk). On-error resync > shorter refresh.

## Divergent views (resolved)
| Topic | Codex | Gemini | Resolution |
|------|------|------|-----------|
| Prompt format | data-interpretation guide + compact JSON | render candles as **CSV** table (Time,O,H,L,C,V) | **Both**: candles as CSV (max density) + a short "evaluate 4h/1h trend → 5m/1m timing → derivatives/liquidations confirm → stale Santiment low-weight" guide |
| Context shape | nested `marketSnapshot: AnalysisMarketSnapshot` (latestPrice, candlesByInterval, derivatives, liquidations, onChain, structure) | flat `klines: Map<String,List<CandleUpdate>>` + curated recentEvents | **Codex's structured snapshot** (cleaner, additive; keep existing fields — Gemini's snippet sloppily changed `portfolioBalance`/`currentRegime` types) |
| Timeframes / lookback | 1m:60, 5m:48, 1h:48, 4h:42 | 15m, 1h, 4h | **1m/5m/1h/4h** with Codex's lookbacks (1m for entry timing); 15m optional |
| Koin scope | `single` | `factory` | `single` (stateless, matches existing `:83`) |
| Storage | add `findRecentByType` + `(symbol,event_type,timestamp)` index | — | **Adopt** (efficient curated per-type windows; stops ticks drowning candles) |

## Unique insights
- **Codex:** WS klines ARE subscribed (`kline.60`/`kline.240`, `SubscriptionPlan.kt:25` → `MarketEvent.CandleUpdate` `MarketEvent.kt:86`) but the mixed-type timestamp-ordered `findRecent` lets ticks displace sparse candles (only 24 in DB). `createOrder` 10002-retry must reuse the **exact same body/`orderLinkId`** (idempotent). Hydrate Santiment last-good from persisted `market_events` on boot; expose reset/retry in `/status`.
- **Gemini (key catch):** `SantimentCollectorImpl` **actively MUTES** the bot — it *skips signal detection* when data is flagged stale. So a 429 doesn't just thin sentiment, it can suppress signals. Widen the staleness window during soft-degrade so degraded-but-recent metrics still feed the AI. Optional AppConfig hard-degrade (disable high-cost metrics at >90% monthly quota).
- **Claude:** `AiPromptBuilder.build` `json.encodeToString`s the whole context, so new `AnalysisContext` fields auto-appear — but the providers are right that active CSV formatting is worth it for density. Uptime is irrelevant: `findRecent(limit=200)` is a hard cap, so the ~2-min window is permanent (not a warm-up artifact).

## Synthesized fix plan (for a fresh lean session — multi-module, §12)
**PRIMARY — context enrichment (the lever):**
1. `core/api/MarketDataProvider.kt` — `interface MarketDataProvider { suspend fun getKlines(symbol, interval, limit): List<MarketEvent.CandleUpdate> }`.
2. `bybit/.../BybitMarketDataProviderImpl.kt` (internal) — wraps `BybitRestClient.getKlines`; maps reverse-chrono `[start,o,h,l,c,v,turnover]` → oldest→newest `CandleUpdate`; strict row-length/parse validation; keep Bybit DTOs internal. Bind `single<MarketDataProvider>(named("bybit"))` in `BybitModule.kt`.
3. `core/model/AnalysisResult.kt` — add `marketSnapshot: AnalysisMarketSnapshot?` (candlesByInterval + latestPrice + recent derivatives/liquidations/onChain + simple local structure: recent high/low, trend). Strict-DTO.
4. `app/.../AnalysisContextBuilder.kt` (new) — fetch klines (1m/5m/1h/4h) in parallel via the port; pull curated per-type windows via new `findRecentByType` (last ~20 each: derivative, liquidation, on-chain) + latest price; compute simple structure locally; cap/curate `recentEvents` (NO 200-tick dump). Inject `MarketDataProvider` into `AnalysisCycleWorker` (Koin).
5. `core/api/Repository.kt` + `storage/.../ExposedMarketEventRepository.kt` + `MarketEventsTable.kt` — add `findRecentByType(symbol, eventType, limit)` + `(symbol,event_type,timestamp)` index (dbmate migration).
6. `ai-common/AiPromptBuilder.kt` — render `candlesByInterval` as CSV blocks + add the short interpretation guide; keep rest compact JSON. Update snapshot tests.

**SECONDARY:**
- **Santiment:** (a) global `Retry-After`/reset backoff (`AtomicLong pausePollingUntil`, all pollers check it) in `MetricPoller`/quota state; (b) **stop muting** — widen the staleness window during soft-degrade in `SantimentCollectorImpl` so last-good metrics still flow; (c) hydrate last-good from persisted `market_events` on boot; (d) optional hard-degrade at >90% monthly quota.
- **Bybit 10002:** central try/catch in `privateGet`/`privatePost` → `code==10002` → `ensureClockSynced(force=true)` → retry once; `createOrder` reuses exact body/`orderLinkId`; do NOT retry network/timeouts on order-create without first querying by `orderLinkId`.

**TEST PLAN:** `BybitMarketDataProviderTest` (parse/order/invalid-row/strict-DTO); `AnalysisContextBuilderTest` (candles populated, recentEvents capped); `AiPromptBuilderTest` (CSV sections appear); worker test w/ fake `MarketDataProvider`; Bybit 10002 force-resync-retry test; Santiment global-cooldown + stale-emit test.

**SEQUENCING:** primary candle-enrichment first → redeploy → **re-OBSERVE per-provider confidence + consensus pass rate** (does avg clear 0.6? do signals fire?). Only then revisit exits (C.P0), gate (B.P1), OPE (B.P0′). Clock-hardening before any live order flow.
**RISK:** multi-module + prompt change → fresh session, build-verify (`:app:installDist` + tests) before push. Watch token cost vs the $30/day cap after deploy.
