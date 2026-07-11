package com.marketdump.app

import com.marketdump.app.logging.RecentEventRingBuffer
import com.marketdump.core.api.RiskManager
import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.api.TradingUniverse
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackTrigger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

/**
 * JDK HttpServer ops endpoints (Phase 3b-ops; Loop 20 adds /workerz, /metrics, /threaddump). No Ktor server dep added —
 * the JDK built-in is enough for paper-phase ops and avoids a second server stack.
 *
 * - `GET /healthz` — 200 while the server is up. Docker HEALTHCHECK hook.
 * - `GET /readyz`  — 200 when all workers are fresh AND no TRADING_HALTED or
 *                    AI_PROVIDERS_UNAVAILABLE fallback is active. 503 otherwise,
 *                    with a short body naming the reason.
 * - `GET /status`  — 200 with structured JSON: workers + fallbacks + config + cached portfolio.
 *
 * The server binds to [AppConfig.healthBindHost]:[AppConfig.healthPort] so Docker
 * can override to `0.0.0.0` while host defaults to loopback.
 */
class HealthHttpServer(
    private val config: AppConfig,
    private val heartbeat: WorkerHeartbeatRegistry,
    private val workerHealthPolicy: WorkerHealthPolicy,
    private val riskManager: RiskManager,
    private val runtimeSnapshot: RuntimeSnapshot,
    private val recentEvents: RecentEventRingBuffer,
    private val santimentQuotaState: SantimentQuotaState? = null,
    private val tradingUniverse: TradingUniverse? = null,
    private val now: () -> kotlin.time.Instant = { Clock.System.now() },
) {

    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    fun start() {
        if (server != null) {
            logger.warn { "HealthHttpServer.start() called twice — ignoring" }
            return
        }
        val address = InetSocketAddress(config.healthBindHost, config.healthPort)
        val s = HttpServer.create(address, 0)
        s.createContext("/healthz") { exchange -> handleSafe(exchange, ::healthz) }
        s.createContext("/readyz") { exchange -> handleSafe(exchange, ::readyz) }
        s.createContext("/workerz") { exchange -> handleSafe(exchange, ::workerz) }
        s.createContext("/metrics") { exchange -> handleSafe(exchange, ::metrics) }
        s.createContext("/threaddump") { exchange -> handleSafe(exchange, ::threaddump) }
        s.createContext("/status") { exchange -> handleSafe(exchange, ::status) }
        // Loop 20: small fixed pool so a slow /threaddump can't starve /workerz + the Docker healthcheck
        // (the JDK default executor is a single thread). Caller-owned → we shut it down in stop() (Codex P2).
        val exec = Executors.newFixedThreadPool(3)
        s.executor = exec
        s.start()
        server = s
        executor = exec
        logger.info { "HealthHttpServer listening on ${config.healthBindHost}:${config.healthPort}" }
    }

    fun stop(gracefulMs: Int = 2000) {
        val s = server ?: return
        try {
            s.stop((gracefulMs / 1000).coerceAtLeast(0))
            logger.info { "HealthHttpServer stopped" }
        } catch (e: Exception) {
            logger.warn(e) { "HealthHttpServer stop failed" }
        } finally {
            // JDK HttpServer.stop() does NOT shut down a caller-supplied executor — do it ourselves so the
            // non-daemon pool threads can't leak and keep the JVM/test process alive (Codex P2).
            executor?.shutdownNow()
            executor = null
            server = null
        }
    }

    /** Test hook — actual bound port (`0` in tests means "any free port"). */
    fun boundPort(): Int = server?.address?.port ?: -1

    // --- Handlers ---

    private fun healthz(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "text/plain", "method not allowed")
            return
        }
        respond(exchange, 200, "text/plain", "ok")
    }

    private fun readyz(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "text/plain", "method not allowed")
            return
        }
        val reasons = runBlocking { computeReadinessReasons() }
        if (reasons.isEmpty()) {
            respond(exchange, 200, "text/plain", "ready")
        } else {
            respond(exchange, 503, "text/plain", "not ready: ${reasons.joinToString("; ")}")
        }
    }

    private fun status(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "application/json", """{"error":"method not allowed"}""")
            return
        }
        val json = runBlocking { buildStatusJson() }
        respond(exchange, 200, "application/json", json)
    }

    /**
     * Loop 20: worker-staleness-only readiness for the container HEALTHCHECK + watchdog. Unlike /readyz
     * it does NOT consider trading fallbacks (a durable TRADING_HALTED is a trading state, not a
     * process-liveness failure, and must never drive container restarts).
     */
    private fun workerz(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "text/plain", "method not allowed")
            return
        }
        val reasons = staleWorkerReasons(now())
        if (reasons.isEmpty()) respond(exchange, 200, "text/plain", "ok")
        else respond(exchange, 503, "text/plain", "not ready: ${reasons.joinToString("; ")}")
    }

    /** Loop 20: hand-rolled Prometheus text — per-worker liveness ages + stale gauges (no new dependency). */
    private fun metrics(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "text/plain", "method not allowed")
            return
        }
        respond(exchange, 200, "text/plain; version=0.0.4", buildMetricsText(now()))
    }

    /**
     * Loop 20: on-demand JVM thread dump via Thread.getAllStackTraces() — the runtime image is JRE-only
     * (no jstack/jmap), so this turns the next liveness incident into a single curl. Served on the small
     * fixed pool so it can't starve /workerz.
     */
    private fun threaddump(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respond(exchange, 405, "text/plain", "method not allowed")
            return
        }
        respond(exchange, 200, "text/plain", buildThreadDump())
    }

    // --- Readiness logic ---

    /** Stale ENABLED workers per [WorkerHealthPolicy] (config-aware — disabled workers are excluded). */
    internal fun staleWorkerReasons(at: kotlin.time.Instant): List<String> =
        workerHealthPolicy.readinessWorkers()
            .filter { heartbeat.isStale(it.name, it.threshold, at) }
            .map { "worker '${it.name}' stale (> ${it.threshold.inWholeSeconds}s)" }

    internal suspend fun computeReadinessReasons(at: kotlin.time.Instant = now()): List<String> {
        val reasons = mutableListOf<String>()
        reasons += staleWorkerReasons(at)
        val fallbacks = riskManager.activeFallbackStates()
        for (state in fallbacks) {
            if (state.mode == FallbackMode.TRADING_HALTED) {
                reasons += "fallback TRADING_HALTED (${state.trigger ?: "?"})"
            }
            if (state.trigger == FallbackTrigger.AI_PROVIDERS_UNAVAILABLE) {
                reasons += "fallback AI_PROVIDERS_UNAVAILABLE"
            }
        }
        return reasons
    }

    // --- Status JSON ---

    internal suspend fun buildStatusJson(at: kotlin.time.Instant = now()): String {
        val thresholds = workerHealthPolicy.readinessWorkers().associate { it.name to it.threshold }
        val workersJson = heartbeat.snapshot().entries
            .sortedBy { it.key }
            .joinToString(",") { (name, r) ->
                val stale = thresholds[name]?.let { heartbeat.isStale(name, it, at) } ?: false
                """"$name":{"lastAttemptAt":${jsonString(r.lastAttemptAt.toString())},""" +
                    """"lastSuccessAt":${jsonNullable(r.lastSuccessAt?.toString())},""" +
                    """"ageSeconds":${heartbeat.ageSeconds(name, at) ?: "null"},""" +
                    """"successAgeSeconds":${heartbeat.successAgeSeconds(name, at) ?: "null"},""" +
                    """"lastFailureAt":${jsonNullable(r.lastFailureAt?.toString())},""" +
                    """"lastFailure":${jsonNullable(r.lastFailure)},""" +
                    """"stale":$stale}"""
            }

        val fallbacksJson = riskManager.activeFallbackStates()
            .joinToString(",") { state ->
                """{"trigger":${jsonString(state.trigger?.name ?: "null")},""" +
                    """"mode":${jsonString(state.mode.name)},""" +
                    """"activatedAt":${jsonNullable(state.activatedAt?.toString())},""" +
                    """"expiresAt":${jsonNullable(state.expiresAt?.toString())}}"""
            }

        val portfolio = runtimeSnapshot.portfolio()
        val portfolioJson = if (portfolio != null) {
            """{"totalEquityUsd":${portfolio.balance.totalEquityUsd},""" +
                """"availableBalanceUsd":${portfolio.balance.availableBalanceUsd},""" +
                """"unrealizedPnlUsd":${portfolio.balance.unrealizedPnlUsd},""" +
                """"realizedPnlUsd":${portfolio.balance.realizedPnlUsd},""" +
                """"updatedAt":${jsonString(portfolio.updatedAt.toString())}}"""
        } else "null"

        val configJson = """{"operatingPhase":${jsonString(config.operatingPhase.name)},""" +
            """"tradingMode":${jsonString(config.tradingMode.name)},""" +
            """"portfolioInitialUsd":${config.portfolioInitialUsd},""" +
            """"aiDailySpendCapUsd":${config.aiDailySpendCapUsd},""" +
            """"healthPort":${config.healthPort},""" +
            """"healthBindHost":${jsonString(config.healthBindHost)}}"""

        // Read from in-memory ring buffer — NEVER the DB. Health surfaces must not
        // do I/O exactly when an oncall needs visibility most (codex review fix #3).
        val recentTelemetryJson = recentEvents.snapshot()
            .joinToString(",") { e ->
                """{"timestamp":${jsonString(e.timestamp.toString())},""" +
                    """"severity":${jsonString(e.severity.name)},""" +
                    """"eventType":${jsonString(e.eventType)},""" +
                    """"workerName":${jsonNullable(e.workerName)},""" +
                    """"cycleId":${jsonNullable(e.cycleId)},""" +
                    """"symbol":${jsonNullable(e.symbol)},""" +
                    """"message":${jsonString(e.message)}}"""
            }

        // Read from in-memory quota snapshot — NEVER from DB. Mirrors the
        // recentTelemetryEvents pattern: health surfaces must do no I/O. When the santiment master
        // gate is OFF the quota renders null unconditionally (a stale snapshot must not look live).
        val santimentQuotaJson = if (!config.santimentEnabled) {
            "null"
        } else {
            santimentQuotaState?.snapshot()?.let { q ->
                """{"remainingMonth":${q.remainingMonth ?: "null"},""" +
                    """"remainingHour":${q.remainingHour ?: "null"},""" +
                    """"remainingMinute":${q.remainingMinute ?: "null"},""" +
                    """"softDegradeActive":${q.softDegradeActive},""" +
                    """"updatedAt":${jsonNullable(q.updatedAt?.toString())}}"""
            } ?: "null"
        }

        // Snapshot once so the JSON stays consistent if a future engine-backed
        // universe updates between iterations.
        val tradingUniverseJson = tradingUniverse?.activeAssets()?.joinToString(",") { asset ->
            """{"tradingSymbol":${jsonString(asset.tradingSymbol)},""" +
                """"santimentSlug":${jsonString(asset.santimentSlug)},""" +
                """"ticker":${jsonString(asset.ticker)},""" +
                """"tier":${jsonString(asset.tier.name)}}"""
        }?.let { "[$it]" } ?: "null"

        return """{"timestamp":${jsonString(at.toString())},""" +
            """"workers":{$workersJson},""" +
            """"fallbacks":[$fallbacksJson],""" +
            """"config":$configJson,""" +
            """"portfolio":$portfolioJson,""" +
            """"recentTelemetryEvents":[$recentTelemetryJson],""" +
            """"santimentEnabled":${config.santimentEnabled},""" +
            """"santimentQuota":$santimentQuotaJson,""" +
            """"tradingUniverse":$tradingUniverseJson}"""
    }

    // --- Plumbing ---

    private fun handleSafe(exchange: HttpExchange, handler: (HttpExchange) -> Unit) {
        try {
            handler(exchange)
        } catch (e: Exception) {
            logger.warn(e) { "Health handler failed: ${exchange.requestMethod} ${exchange.requestURI.path}" }
            respond(exchange, 500, "text/plain", "internal error")
        } finally {
            exchange.close()
        }
    }

    private fun respond(exchange: HttpExchange, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "$contentType; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** Loop 20: Prometheus-text metrics — per-worker attempt/success ages + a stale gauge. No dependency. */
    private fun buildMetricsText(at: kotlin.time.Instant): String {
        val sb = StringBuilder()
        sb.append("# HELP marketdump_worker_last_attempt_age_seconds Seconds since worker last attempted a cycle.\n")
        sb.append("# TYPE marketdump_worker_last_attempt_age_seconds gauge\n")
        sb.append("# HELP marketdump_worker_last_success_age_seconds Seconds since worker last succeeded.\n")
        sb.append("# TYPE marketdump_worker_last_success_age_seconds gauge\n")
        sb.append("# HELP marketdump_worker_stale Worker stale per its readiness threshold (1=stale,0=fresh).\n")
        sb.append("# TYPE marketdump_worker_stale gauge\n")
        for (spec in workerHealthPolicy.readinessWorkers()) {
            val lbl = "worker=\"${spec.name}\""
            heartbeat.ageSeconds(spec.name, at)?.let { sb.append("marketdump_worker_last_attempt_age_seconds{$lbl} $it\n") }
            heartbeat.successAgeSeconds(spec.name, at)?.let { sb.append("marketdump_worker_last_success_age_seconds{$lbl} $it\n") }
            val stale = if (heartbeat.isStale(spec.name, spec.threshold, at)) 1 else 0
            sb.append("marketdump_worker_stale{$lbl} $stale\n")
        }
        return sb.toString()
    }

    /** Loop 20: JRE-safe thread dump (no jstack in the runtime image) — name, id, state, stack per thread. */
    private fun buildThreadDump(): String {
        val traces = Thread.getAllStackTraces()
        val sb = StringBuilder()
        sb.append("# JVM thread dump — ${traces.size} threads\n\n")
        for ((thread, frames) in traces.entries.sortedBy { it.key.name }) {
            @Suppress("DEPRECATION") // Thread.threadId() is JDK 19+; runtime is JDK 17.
            sb.append("\"${thread.name}\" #${thread.id} ${thread.state}\n")
            for (f in frames) sb.append("\tat ").append(f.toString()).append('\n')
            sb.append('\n')
        }
        return sb.toString()
    }
}

private fun jsonString(raw: String): String {
    val escaped = buildString(raw.length + 8) {
        append('"')
        for (c in raw) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
    return escaped
}

private fun jsonNullable(raw: String?): String = if (raw == null) "null" else jsonString(raw)
