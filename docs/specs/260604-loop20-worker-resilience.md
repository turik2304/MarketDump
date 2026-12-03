# Loop 20 — Worker resilience / liveness hardening (LIVE deploy; paper DEMO)

> Source-of-truth spec for `/dev`. **Full scope A + B + C** (per user direction). Codex co-authored + reviewed (P0/P1/P1/P1/P2 folded). Move to `docs/specs/completed/` on merge.

## Context
On **2026-06-04 ~08:42:10 UTC** the prod app (Loop-18 `acd2754`) silently half-wedged: ALL periodic workers on `Dispatchers.Default` (analysis-cycle, outcome-reconciliation, server-time-sync + PositionReconciler, nonaction-scoring, self-calibration, telemetry-retention) stopped at once while the channel-driven `MarketEventPersistenceWorker` kept flushing. `/healthz` (shallow) stayed green → Docker never restarted it → **~3 h stalled** (no decisions, no outcome capture, no OPE). A SIGQUIT thread dump proved it was **NOT** OOM (heap 156 MB/512 MB, 0 swap), **NOT** thread-pool starvation (18 Default workers idle-parked), **NOT** a blocked/deadlocked call — the worker-loop coroutines were **gone** (silently cancelled/terminated during their post-tick `delay()`). Manual restart recovered everything (incl. recapturing a BTC close that happened *during* the outage). This loop makes that failure mode **impossible to suffer silently** and **self-healing**, and adds the monitoring surface to see it.

## Root cause (confirmed in code; consensus Claude + Codex)
Every periodic worker shares this shape:
```kotlin
private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)   // no CoroutineExceptionHandler
fun start() { scope.launch {
    while (isActive) {
        cycleMutex.withLock { runCycleSafe() }   // try/catch(Exception) lives INSIDE runCycleSafe → wraps only runCycle()
        delay(interval)                            // ← outside ANY catch
    }
} }
```
The per-cycle `try/catch` does **not** wrap the loop boundary. Anything thrown by `withLock`, `delay`, the loop scaffolding, the heartbeat call, or a `CancellationException` at any suspend point escapes to `scope.launch`; with a bare `SupervisorJob` + no handler, a `CancellationException` (or `isActive→false`) ends the loop **silently**, and `Application.kt` never observes the job. `MarketEventPersistenceWorker` survived because it's channel-driven with its try/catch around the work. **Detection infra already exists** (`WorkerHeartbeatRegistry` + `/readyz` staleness thresholds: analysis 12h, outcome-reconciliation 6m, market-event-persistence 5m, self-calibration 36h, telemetry-retention 36h; nonaction-scoring excluded) — nothing acts on it. Latent contributors: Bybit `HttpClient(CIO)` has **no `HttpTimeout`** (`connect_timeout=unknown ms`); `retryOnTransient` catches `Exception` (swallows `CancellationException`).

## Design — Phase A: supervision safety-net
1. **`app/.../WorkerLoop.kt` (NEW)** — supervision wrappers, NOT a fixed scheduling shape (Codex **P0**: heterogeneous schedules):
   - `launchMonitoredJob(scope, workerName, heartbeat, telemetry, block)` — supervision boundary only: `launch(CoroutineName(workerName))`, **record a START heartbeat immediately** (fixes boot flap for daily workers + the 2-min warmup), run the caller's own `block` (its existing loop/warmup/midnight logic untouched), report termination via **ONE authoritative path**: `job.invokeOnCompletion { cause -> emit once }` guarded by an `AtomicBoolean` (Codex **P1**: an in-loop catch that also emits would double-fire). The in-loop guard catches `Throwable` to record local context and **always rethrows `CancellationException`**; `invokeOnCompletion` classifies cause (null = unexpected exit / Cancellation-at-shutdown = intentional / else = fatal) → emits `WORKER_LOOP_TERMINATED`.
   - `launchFixedDelayLoop(scope, workerName, intervalProvider, initialDelay = null, ...)` — thin convenience over `launchMonitoredJob` for simple interval workers (outcome-reconciliation, nonaction-scoring).
2. **Convert the workers** via `launchMonitoredJob`, **preserving each worker's existing scheduling**: analysis keeps its one-time warmup then `body; delay`; self-calibration/telemetry-retention keep `delay(next-UTC-midnight)` *inside* the monitored boundary (delay-before-body); outcome-recon/nonaction use `launchFixedDelayLoop`. **`MarketEventPersistenceWorker` has TWO death surfaces** (Codex **P1**) — the eventbus collector job AND the buffer-flush job — monitor BOTH with distinct `subLoop=eventbus-collector|buffer-flusher` attrs. Keep `runCycleSafe()` (tests) but it is no longer the death boundary.
3. **`app/.../WorkerHeartbeatRegistry.kt`** — add `recordStarted(worker)` (or call `recordAttempt` at loop start) + `ageSeconds(worker, at)` / `snapshotWithAges(at)`.
4. **`app/.../WorkerHealthPolicy.kt` (NEW, Codex P1)** — single **config-aware** source of truth for {enabled workers, staleness thresholds, watchdog-critical set}, consumed by `/workerz`, the watchdog, AND `/readyz` (no duplicated threshold maps). A **disabled** worker (`analysisEnabled`/`selfCalibrationEnabled`/`telemetryDbEnabled`/`nonActionScoringEnabled`=false) is EXCLUDED — else its never-started heartbeat = permanent stale = false `exitProcess` loop.
5. **`app/.../WorkerLivenessWatchdog.kt` (NEW)** — periodic (default 60 s) watchdog over `WorkerHealthPolicy`; if a **critical** worker is stale for N consecutive checks → `WORKER_STALE_FATAL` + `exitProcess(1)` → container restart recovers (THE self-healing path; Docker health alone does not restart). Inject `exit: (Int) -> Unit` for tests; guard with `AtomicBoolean exiting` (first caller wins) so it can't race SIGTERM/shutdown or double-fire. Critical fast set = outcome-reconciliation 6 m, market-event-persistence 5 m, position-reconciler ≈5 m → **~6-min self-heal**; analysis 12 h + daily 36 h included; nonaction-scoring excluded. Honor a startup grace.
6. **`Application.kt`** — start the watchdog **last**, stop it **first** on shutdown (intentional shutdown ≠ fatal). Wire new singletons in `AppModule.kt`.

## Design — Phase B: Bybit client robustness
7. **`bybit/.../di/BybitModule.kt`** — split the shared `single(named("bybitHttp"))` into `bybitRestHttp` (`ContentNegotiation` + **`install(HttpTimeout)`**: connect/socket/request from config) and `bybitWsHttp` (`ContentNegotiation` + `WebSockets`, **no request timeout** — would kill long-lived sockets). `BybitRestClient`→rest, `BybitWsClient`→ws; `PipelineCoordinator` closes both.
8. **`bybit/.../client/BybitRestClient.kt`** — in `retryOnTransient` add `catch (e: CancellationException) { throw e }` *before* the broad `catch (e: Exception)` (cooperative cancellation; don't turn cancellation into a retry loop).
9. **`bybit/.../execution/PositionReconciler.kt`** — add heartbeat + resilient loop boundary. **Move `HealthWorkerNames` + a small `WorkerHeartbeat` interface into `core`** (app & bybit both depend on core; do NOT leave a duplicate app object — Codex (c)); `WorkerHeartbeatRegistry` implements it. Add `HealthWorkerNames.POSITION_RECONCILER` to the policy.

## Design — Phase C: cascade healthcheck pings + metrics
10. **`app/.../HealthHttpServer.kt`** — add **`/workerz`** (worker-staleness only via `WorkerHealthPolicy`, 200/503) for the Docker HEALTHCHECK + watchdog; keep `/readyz` (incl. fallbacks `TRADING_HALTED`/`AI_PROVIDERS_UNAVAILABLE`) for trading-readiness. Add **`/metrics`** (hand-rolled Prometheus text: per-worker `*_last_success_age_seconds` + `*_stale` gauges — no new dependency) and **`/threaddump`** (`Thread.getAllStackTraces()`, JRE-safe). **Give the server a small fixed executor `Executors.newFixedThreadPool(2-3)`** (Codex **P2**: it currently uses the JDK default single thread → a big `/threaddump` would block `/workerz` + Docker healthchecks); keep `/workerz` fast. Enrich `/status` with age-seconds.
11. **External dead-man's-switch (cascade):** optional outbound ping to a configurable `workerMonitorUrl` each watchdog tick **iff all critical workers fresh**; stop pinging when stale → external monitor escalates. Off unless URL set.
12. **`Dockerfile` / `docker-compose.yml`** — HEALTHCHECK `/healthz`→`/workerz`; add `ENV JAVA_TOOL_OPTIONS=-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/reports` (volume already exists). **Do NOT touch the build-stage heap cap** (cold-build OOM risk on the 4 GB box).

## Config + telemetry (no schema/DTO change)
- `core/.../config/AppConfig.kt` + `app/.../AppConfigLoader.kt` (existing `parsed(...)?.let { parseX } ?: base.x` pattern): `workerWatchdogEnabled=true`, `workerWatchdogIntervalSeconds=60`, `workerWatchdogExitOnStale=true`, `workerWatchdogStartupGraceSeconds` (≥ analysis warmup), `bybitHttpConnectTimeoutMillis=15000`, `bybitHttpSocketTimeoutMillis=30000`, `bybitHttpRequestTimeoutMillis=60000`, optional `workerMonitorUrl`. Log them in the AppConfig-resolved line.
- `core/.../telemetry/EventType.kt`: add `WORKER_LOOP_TERMINATED`, `WORKER_STALE_FATAL`, `WORKER_WATCHDOG_STARTED` (string-backed — no migration).

## Risks / edge cases (all must be honored)
- **Boot flap** — start-heartbeats (1/3) MUST land before the watchdog/`/workerz` gate; daily workers + 2-min warmup else false-trip. Watchdog also gated by `workerWatchdogEnabled` + startup grace.
- **Cancellation distinction** — catching `Throwable` must always rethrow `CancellationException`; intentional `stop()`/shutdown emits no fatal telemetry, no exit.
- **Single termination emission** — `invokeOnCompletion` is the only emitter (AtomicBoolean guard); the in-loop catch does not emit.
- **WS timeout** — never put request timeouts on the WS client → that's why clients are split.
- **`/readyz` vs container health** — Docker health uses `/workerz` (worker-only); a durable `TRADING_HALTED` must not cause restart loops.
- **Disabled workers** — excluded from `/workerz` + watchdog via `WorkerHealthPolicy` (config-aware).
- **Watchdog race** — `AtomicBoolean exiting`; require N consecutive stale checks.
- **Module boundary** — `HealthWorkerNames`/`WorkerHeartbeat` in `core` must not create cycles (app→core, bybit→core only); no duplicate app object left behind.
- **Don't regress** the Dockerfile build-stage heap cap.

## Tests
- Worker loop: logs + telemetry on `RuntimeException`, on `Error`, and on unexpected normal completion; intentional `stop()` cancellation emits **no** fatal telemetry; no double-emit (catch + invokeOnCompletion).
- Watchdog: injected `exit` fires on a stale critical worker; does NOT fire for fresh heartbeats / disabled optional workers / during startup grace; no double-exit under concurrent triggers.
- `WorkerHealthPolicy`: disabled worker excluded; thresholds match `/readyz`.
- Persistence: both sub-loops monitored (collector death detected even if flush heartbeat fresh).
- `/workerz` 503 when a worker stale; `/metrics` exposes ages; `/threaddump` returns stacks and does not starve `/workerz`.
- Bybit: REST client has `HttpTimeout`; WS client remains WebSocket-capable; `retryOnTransient` rethrows `CancellationException`.
- PositionReconciler records heartbeat success/failure.

## Verification
- `./gradlew :core:test :strategy:test :bybit:test :app:test` green + full compile (`:app`).
- Post-deploy (DEMO): all workers heartbeat at boot (no `/workerz` flap); `curl localhost:8081/workerz` = ready; `curl /metrics` ages sane; `/threaddump` works; confirm AppConfig-resolved line shows the new knobs.

## Constraints
LIVE deploy → iterate **direct-to-main, NEVER a PR/preview** (preview = PRODUCTION Bybit keys = real money). Branch: `wip/<session>-<slug>` + local **cherry-pick/squash → main flat** (the validate-git hook tries to force `merge --no-ff` → use cherry-pick/squash). NEVER a feature branch / remote push / PR during /dev. Paper-only (DEMO). Strict DTO. Commit trailers `Co-Authored-By: Claude Opus 4.8 (1M context)` + `Powered-By: NuDev 1.0.56`.
