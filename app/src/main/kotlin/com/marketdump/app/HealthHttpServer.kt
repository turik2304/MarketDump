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
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * Worker-name constants — single source of truth consumed by both
 * worker instrumentation and [HealthHttpServer.readyz] staleness checks.
 */
object HealthWorkerNames {
    const val ANALYSIS_CYCLE = "analysis-cycle"
    const val OUTCOME_RECONCILIATION = "outcome-reconciliation"
    const val SELF_CALIBRATION = "self-calibration"
    const val MARKET_EVENT_PERSISTENCE = "market-event-persistence"
    const val TELEMETRY_RETENTION = "telemetry-retention"
    // B.P0′ eval worker — deliberately ABSENT from STALENESS_THRESHOLDS so /readyz never gates on it
    // (a disabled/idle scorer must not 503 readiness). Heartbeat is observability-only.
    const val NONACTION_SCORING = "nonaction-scoring"
}

/**
 * Three-endpoint JDK HttpServer (Phase 3b-ops). No Ktor server dep added —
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
    private val riskManager: RiskManager,
    private val runtimeSnapshot: RuntimeSnapshot,
    private val recentEvents: RecentEventRingBuffer,
    private val santimentQuotaState: SantimentQuotaState? = null,
    private val tradingUniverse: TradingUniverse? = null,
    private val now: () -> kotlin.time.Instant = { Clock.System.now() },
) {

    private var server: HttpServer? = null

    fun start() {
        if (server != null) {
            logger.warn { "HealthHttpServer.start() called twice — ignoring" }
            return
        }
        val address = InetSocketAddress(config.healthBindHost, config.healthPort)
        val s = HttpServer.create(address, 0)
        s.createContext("/healthz") { exchange -> handleSafe(exchange, ::healthz) }
        s.createContext("/readyz") { exchange -> handleSafe(exchange, ::readyz) }
        s.createContext("/status") { exchange -> handleSafe(exchange, ::status) }
        s.executor = null // uses default single-thread executor
        s.start()
        server = s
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

    // --- Readiness logic ---

    internal suspend fun computeReadinessReasons(at: kotlin.time.Instant = now()): List<String> {
        val reasons = mutableListOf<String>()
        for ((worker, threshold) in STALENESS_THRESHOLDS) {
            if (heartbeat.isStale(worker, threshold, at)) {
                reasons += "worker '$worker' stale (> ${threshold.inWholeSeconds}s)"
            }
        }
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
        val workersJson = heartbeat.snapshot().entries
            .sortedBy { it.key }
            .joinToString(",") { (name, r) ->
                val stale = STALENESS_THRESHOLDS[name]?.let { heartbeat.isStale(name, it, at) } ?: false
                """"$name":{"lastAttemptAt":${jsonString(r.lastAttemptAt.toString())},""" +
                    """"lastSuccessAt":${jsonNullable(r.lastSuccessAt?.toString())},""" +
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
        // recentTelemetryEvents pattern: health surfaces must do no I/O.
        val santimentQuotaJson = santimentQuotaState?.snapshot()?.let { q ->
            """{"remainingMonth":${q.remainingMonth ?: "null"},""" +
                """"remainingHour":${q.remainingHour ?: "null"},""" +
                """"remainingMinute":${q.remainingMinute ?: "null"},""" +
                """"softDegradeActive":${q.softDegradeActive},""" +
                """"updatedAt":${jsonNullable(q.updatedAt?.toString())}}"""
        } ?: "null"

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

    companion object {
        val STALENESS_THRESHOLDS: Map<String, Duration> = mapOf(
            HealthWorkerNames.ANALYSIS_CYCLE to 12.hours,
            HealthWorkerNames.OUTCOME_RECONCILIATION to 6.minutes,
            HealthWorkerNames.SELF_CALIBRATION to 36.hours,
            HealthWorkerNames.MARKET_EVENT_PERSISTENCE to 5.minutes,
            HealthWorkerNames.TELEMETRY_RETENTION to 36.hours,
        )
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
