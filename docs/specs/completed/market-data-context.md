# Implementation Plan — "All Fixes" (context enrichment + Santiment 429 + Bybit 10002)
Co-authored: Claude + Codex (adopted ultra thread) + 2 Explore agents. Source diagnosis: `260601-SYNTHESIS.md`.

## Context
MarketDump has made **0 trades all-time**. Root cause (3-way confirmed): the AI is **context-starved** — `AnalysisCycleWorker.kt:214` feeds providers `findRecent(symbol, limit=200)` ≈ ~2 min of raw price ticks; `AnalysisContext` (`AnalysisResult.kt:47`) has only `recentEvents` (no candles/structure); the prompt JSON-dumps it. All 3 providers explicitly return NEUTRAL/empty ("no candles, no higher-timeframe structure") → confidence stays ~0.4–0.58, below the 0.6 consensus gate → no trades. Two secondary issues compound/threaten it: Santiment `429` thins+**mutes** sentiment signals; a host clock-step can still cause a transient Bybit `10002` on a signed order. This plan fixes all three, primary first.

## Guiding constraints (repo conventions — verified)
- **Strict DTOs** (`BybitResponses.kt:6-27`): keep `BybitRestClient` `internal`; validate kline row length/parsing in the adapter, don't add lenient DTO defaults.
- **Koin DI**: internal impl → public `core` port, bound `single<Port>(named("bybit"))` (pattern at `BybitModule.kt:83-85`).
- **Schema**: Exposed `SchemaUtils.createMissingTablesAndColumns` in `DatabaseFactory` (NO dbmate) — declare new indexes in `MarketEventsTable.init{}` (matches the 3 existing).
- Additive, defaulted `AnalysisContext` fields (existing constructors/tests must still compile).

## ⚠ Top risk & sequencing
Wiring `AnalysisCycleWorker` to the new builder **before** the contract/adapter/fakes are stable can turn "bad context" into **"no analysis cycles."** Implement in this order; worker wiring LAST, behind tests:
**(1) core contracts → (2) storage → (3) Bybit kline adapter → (4) context builder → (5) prompt → (6) worker wiring → then (7) Santiment, (8) Bybit 10002.**

## PRIMARY — AI context enrichment

### 1. Core contracts (`core`)
- `core/api/Repository.kt`: add `findRecentByType(symbol, eventType, limit): List<MarketEvent>`. Use a stable `MarketEventType` enum mirroring the stored names in `ExposedMarketEventRepository.kt:85-93` (`PRICE_UPDATE`, `CANDLE_UPDATE`, `DERIVATIVE_METRIC`, `LIQUIDATION_EVENT`, `ON_CHAIN_METRIC`, …).
- `core/api/KlineProvider.kt` (new): `suspend fun getKlines(symbol, interval, limit, category="linear"): List<MarketEvent.CandleUpdate>`. (`CandleUpdate` already exists `MarketEvent.kt:86-98` with `interval`+OHLCV+`confirmed`.)
- `core/model/AnalysisResult.kt`: add `marketSnapshot: AnalysisMarketSnapshot? = null` to `AnalysisContext` (additive/defaulted, strict-`@Serializable`). `AnalysisMarketSnapshot` = `latestPrice`, `candlesByInterval: Map<String,List<CandleUpdate>>`, `derivativesRecent`, `liquidationsRecent`, `onChainRecent`, `structure` (return %, trend slope, recent high/low, approx S/R, volatility/range).

### 2. Storage (`storage`)
- `MarketEventsTable.kt`: add `index(false, symbol, eventType, timestamp)` in `init{}` (auto-applied by `SchemaUtils.createMissingTablesAndColumns`; for the live DB it adds the missing index. If explicit control is preferred, an idempotent `CREATE INDEX IF NOT EXISTS` in `DatabaseFactory` is the fallback).
- `ExposedMarketEventRepository.kt`: implement `findRecentByType` = `findRecent`'s symbol/news-symbol matching + `eventType eq …`, `ORDER BY timestamp DESC LIMIT n`, reuse the existing payload decode.

### 3. Bybit kline adapter (`bybit`)
- `bybit/market/BybitKlineProvider.kt` (new, internal): depends on internal `BybitRestClient`; calls `getKlines` (`:78`) per interval; maps `BybitKlineResult.list` (`List<List<String>>`, reverse-chrono `[start,o,h,l,c,v,turnover]`) → **oldest→newest** `MarketEvent.CandleUpdate`; validates row length (==7) + strict parse (fail-fast).
- `BybitModule.kt`: `single<KlineProvider>(named("bybit")) { BybitKlineProvider(get()) }` (mirrors `DataCollector`/`TradeExecutor` at `:83-85`).

### 4. Analysis context builder (`app`)
- `app/AnalysisContextBuilder.kt` (new): deps `MarketEventRepository`, `KlineProvider`, `AppConfig`. Fetch klines in parallel (`coroutineScope`/`async`) for intervals **`1,5,60,240`**, lookbacks **`60/48/48/42`**. Pull curated windows via `findRecentByType` (latest price; last ~20 derivative; last ~20 liquidation; last ~20 on-chain/social). Compute `structure` locally. Build `AnalysisContext` with `marketSnapshot` + a small curated `recentEvents` (NOT 200 ticks).
- `AnalysisCycleWorker.kt:214`: replace `findRecent(limit=200)` with the builder. **Do NOT skip the symbol when raw events are empty if klines exist.** **Preserve `DecisionContext.latestEvents`** (`DecisionEngineImpl` reads latest `PriceUpdate` for entry price) — if no price tick exists, synthesize a transient (non-persisted) `PriceUpdate` from the latest 1m candle close.
- `AppModule.kt`: register `AnalysisContextBuilder`; inject `get<KlineProvider>(named("bybit"))`.

### 5. Prompt (`ai-common`)
- `AiPromptBuilder.kt:45`: render `candlesByInterval` as compact **CSV** blocks (`time,open,high,low,close,volume`) + a short interpretation guide (4h/1h regime → 5m/1m timing → derivatives/liquidations confirm → stale Santiment low-weight). Keep deterministic (all 3 providers share `build`); update snapshot tests.

## SECONDARY — Santiment 429 (`santiment`)
- `SantimentGraphQlClient.kt`: already parses `retry-after` (`:80`) but the poller ignores it.
- `MetricPoller.kt`: before polling, honor `quotaState.snapshot().retryAfter/resetHour` — global pause/backoff until reset. On 429 (`:137-144`) emit stale for **all** remaining assets in the cycle (already does for current asset).
- `SantimentCollectorImpl.kt:104` (`if (isStale) return`): replace the unconditional mute with a **tiered freshness window** — `STALE_MULTIPLIER` 2 (normal) → 6 (soft-degrade) → 12 (active quota backoff); run detection on stale data only within the widened window (don't detect on arbitrarily-old data).
  - **(Codex) Dependency:** `SantimentCollectorImpl` ctor (`:40`) has only detector/universe/telemetry/clock — **no quota/backoff visibility**. Inject `SantimentQuotaState?` (or a small `StalenessPolicy`) and wire it in `SantimentModule.kt:66`, else "active-backoff" can't be distinguished from normal stale fallback.
- **Hydration (refine — Codex):** `OnChainMetric` stores only `metricName`/`value`/`metadata` (`MarketEvent.kt:42`; metadata carries slug/stale, **not** interval) and the detector is **series-based**. So inject `MarketEventRepository`, query a large per-symbol `ON_CHAIN_METRIC` window, **group by `metricName`+slug** (start stamping `interval` into metadata going forward), and **skip ambiguous legacy rows**. Given the complexity, hydration MAY be split into a follow-up so it can't jeopardize the primary fix.
- Note: this is partly an **operator/account** matter too (monthly quota); code changes reduce its blast radius.

## SECONDARY — Bybit 10002 hardening (`bybit`)
- `BybitRestClient.kt`: add `ensureClockSynced(force=true)`. Centralize signed execution so the **timestamp/signature are recomputed inside each attempt**. On a decoded `retCode==10002`: force-sync → recompute → **retry once**. Keep `privatePost` non-retrying for network/timeouts. `createOrder` retries **only** on confirmed `10002`, **resending the identical request body captured before the first attempt** (incl. its `orderLinkId`). **(Codex) Do NOT call `OrderLinkIdFactory.generate()` again in the retry path** — it increments an hourly seq (`OrderLinkIdFactory.kt:23`); safety comes from the byte-identical resend (Bybit dedups by `orderLinkId`), not from a "deterministic" ID. Body is built at `BybitTradeExecutorImpl.kt:195-210`.

## Test plan
- `core`: `AnalysisMarketSnapshot` serialization (round-trip, strict).
- `storage`: `findRecentByType` filtering + DESC ordering + symbol/news matching.
- `bybit`: `BybitKlineProviderTest` (row parse, reverse→forward ordering, bad-row rejection, strict DTO); `BybitRestClient` 10002 force-resync-retry (signed GET + createOrder same-body) via Ktor MockEngine. **(Codex) Add `testImplementation("io.ktor:ktor-client-mock:3.1.3")` to `bybit/build.gradle.kts` (not present today — prefer the version catalog, as the AI modules already do).**
- `app`: `AnalysisContextBuilderTest` (candles populated, recentEvents curated/capped, price fallback); update `AnalysisCycleWorker*Test` fakes for `KlineProvider`.
- `ai-common`: prompt contains CSV candle blocks + guide (snapshot).
- `santiment`: global backoff honors retry-after; tiered staleness under soft-degrade; hydration from `market_events`.

## Verification (end-to-end, after deploy — paper/DEMO)
1. Local `./gradlew :app:installDist test` green before any push (direct-to-main only; PR previews use prod keys).
2. Deploy; **re-OBSERVE** (mandatory log scan + DB): per-provider `confidence_score` distribution and consensus pass rate — does avg clear 0.6? do `signals` populate? Confirm `Bybit server-time synced` + no `10002`; watch AI spend vs $30/day cap (denser context should keep it ~$11/day).
3. Success metric = **confidence/consensus rises and the first decisions/outcomes appear** — only then revisit exits (C.P0), gate (B.P1), OPE (B.P0′).

## Codex review — incorporated
4 new findings folded in above: (1) tiered-staleness needs `SantimentQuotaState`/`StalenessPolicy` injected into `SantimentCollectorImpl` + wired in `SantimentModule.kt:66`; (2) hydration is series-based & legacy rows lack interval → grouped query + skip ambiguous rows (may be a follow-up); (3) add `ktor-client-mock` test dep to `bybit`; (4) `createOrder` 10002-retry resends the captured body, no `orderLinkId` regen. **Entry-price fallback verified sound** (`DecisionEngineImpl.kt:143/155`). No settled decisions revisited.

## Rejected alternatives
Bigger `findRecent` limit (redundant ticks, token cost); public `BybitRestClient` (breaks module boundary); klines on `TradeExecutor` (mixes market-data + execution); persisted-candles-only (sparse + weak query shape — on-demand REST is minimal-sufficient).
