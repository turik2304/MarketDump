package com.marketdump.app

import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.health.HealthWorkerNames
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.TradeAction
import com.marketdump.core.model.DecisionOutcome
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URI
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class HealthHttpServerTest {

    private class FakeRiskManager(
        private val fallbacks: MutableList<FallbackState> = mutableListOf(),
    ) : RiskManager {
        override suspend fun assess(
            decision: ProposedDecision,
            portfolioBalance: PortfolioBalance,
            openPositions: List<Position>,
        ): RiskAssessment = error("not used in health tests")
        override suspend fun recordOutcome(outcome: DecisionOutcome) = Unit
        override suspend fun recomputeLossFallbacks() = Unit
        override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean = true
        override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) {
            fallbacks += FallbackState(
                mode = modeFor(trigger),
                trigger = trigger,
                activatedAt = Clock.System.now(),
            )
        }
        override suspend fun deactivateFallback(trigger: FallbackTrigger) {
            fallbacks.removeAll { it.trigger == trigger }
        }
        override suspend fun activeFallbackStates(): List<FallbackState> = fallbacks.toList()
        override suspend fun isEligibleAsset(symbol: String): Boolean = true
        override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double = 0.0
        override suspend fun isInCooldown(symbol: String): Boolean = false
        override suspend fun setCooldown(symbol: String) = Unit

        private fun modeFor(trigger: FallbackTrigger): FallbackMode = when (trigger) {
            FallbackTrigger.DAILY_LOSS_EXCEEDED,
            FallbackTrigger.WEEKLY_LOSS_EXCEEDED,
            FallbackTrigger.LOSS_CLUSTERING,
            FallbackTrigger.LIVE_UNDERPERFORMS_PAPER -> FallbackMode.TRADING_HALTED
            FallbackTrigger.INSUFFICIENT_OUTCOMES,
            FallbackTrigger.CALIBRATION_DRIFT -> FallbackMode.FROZEN_POLICY
            FallbackTrigger.AI_PROVIDERS_UNAVAILABLE -> FallbackMode.RISK_ONLY
            FallbackTrigger.DATA_SOURCE_UNAVAILABLE -> FallbackMode.DEGRADED_DATA
            FallbackTrigger.EXCHANGE_INCIDENT -> FallbackMode.ALERT_ONLY
        }
    }

    private lateinit var server: HealthHttpServer
    private lateinit var heartbeat: WorkerHeartbeatRegistry
    private lateinit var policy: WorkerHealthPolicy
    private lateinit var risk: FakeRiskManager
    private lateinit var snapshot: RuntimeSnapshot
    private var clockNow: Instant = Instant.parse("2026-04-19T00:00:00Z")

    @BeforeEach
    fun setUp() {
        heartbeat = WorkerHeartbeatRegistry(now = { clockNow })
        policy = WorkerHealthPolicy(AppConfig.DEFAULT)
        risk = FakeRiskManager()
        snapshot = RuntimeSnapshot()
        server = HealthHttpServer(
            config = AppConfig.DEFAULT.copy(healthPort = 0, healthBindHost = "127.0.0.1"),
            heartbeat = heartbeat,
            workerHealthPolicy = policy,
            riskManager = risk,
            runtimeSnapshot = snapshot,
            recentEvents = com.marketdump.app.logging.RecentEventRingBuffer(),
            now = { clockNow },
        )
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    private fun fetch(path: String): Pair<Int, String> {
        val url = URI("http://127.0.0.1:${server.boundPort()}$path").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 2000
        conn.readTimeout = 2000
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        return code to body
    }

    @Test
    fun `healthz returns 200 while server is up`() {
        val (code, body) = fetch("/healthz")
        assertEquals(200, code)
        assertTrue(body.contains("ok"))
    }

    @Test
    fun `readyz is 503 before any worker heartbeat`() {
        val (code, body) = fetch("/readyz")
        assertEquals(503, code)
        assertTrue(body.contains("stale"), "body was: $body")
    }

    @Test
    fun `readyz is 200 when all workers fresh and no blocking fallback`() {
        freshenAllWorkers()
        val (code, _) = fetch("/readyz")
        assertEquals(200, code)
    }

    @Test
    fun `readyz is 503 when TRADING_HALTED is active`() = runBlocking {
        freshenAllWorkers()
        risk.activateFallback(FallbackTrigger.DAILY_LOSS_EXCEEDED)
        val (code, body) = fetch("/readyz")
        assertEquals(503, code)
        assertTrue(body.contains("TRADING_HALTED"), "body was: $body")
    }

    @Test
    fun `readyz is 503 when AI_PROVIDERS_UNAVAILABLE is active`() = runBlocking {
        freshenAllWorkers()
        risk.activateFallback(FallbackTrigger.AI_PROVIDERS_UNAVAILABLE)
        val (code, body) = fetch("/readyz")
        assertEquals(503, code)
        assertTrue(body.contains("AI_PROVIDERS_UNAVAILABLE"), "body was: $body")
    }

    @Test
    fun `status returns structured JSON with workers, fallbacks, config, portfolio`() = runBlocking {
        freshenAllWorkers()
        risk.activateFallback(FallbackTrigger.INSUFFICIENT_OUTCOMES)
        snapshot.updatePortfolio(PortfolioBalance(totalEquityUsd = 10_000.0, availableBalanceUsd = 8_000.0), clockNow)

        val (code, body) = fetch("/status")
        assertEquals(200, code)
        assertTrue(body.contains("\"workers\":"), body)
        assertTrue(body.contains(HealthWorkerNames.ANALYSIS_CYCLE), body)
        assertTrue(body.contains("\"fallbacks\":"), body)
        assertTrue(body.contains("INSUFFICIENT_OUTCOMES"), body)
        assertTrue(body.contains("\"config\":"), body)
        assertTrue(body.contains("\"portfolio\":"), body)
        assertTrue(body.contains("10000"), "portfolio should include totalEquityUsd=10000, got: $body")
    }

    @Test
    fun `status reports portfolio null before first cycle`() {
        val (code, body) = fetch("/status")
        assertEquals(200, code)
        assertTrue(body.contains("\"portfolio\":null"), body)
    }

    @Test
    fun `status reports santimentQuota null when no quota state injected`() {
        val (code, body) = fetch("/status")
        assertEquals(200, code)
        assertTrue(body.contains("\"santimentQuota\":null"), body)
    }

    @Test
    fun `status reports santimentQuota fields when quota state injected`() {
        val fakeSnapshot = com.marketdump.core.api.SantimentQuotaSnapshot.EMPTY.copy(
            remainingMonth = 12_500,
            remainingHour = 3_800,
            remainingMinute = 97,
            softDegradeActive = false,
            updatedAt = clockNow,
        )
        val quota = object : com.marketdump.core.api.SantimentQuotaState {
            override fun snapshot() = fakeSnapshot
        }
        // Replace server with one that has quota wired in
        server.stop(0)
        server = HealthHttpServer(
            config = AppConfig.DEFAULT.copy(healthPort = 0, healthBindHost = "127.0.0.1"),
            heartbeat = heartbeat,
            workerHealthPolicy = policy,
            riskManager = risk,
            runtimeSnapshot = snapshot,
            recentEvents = com.marketdump.app.logging.RecentEventRingBuffer(),
            santimentQuotaState = quota,
            now = { clockNow },
        )
        server.start()

        val (code, body) = fetch("/status")
        assertEquals(200, code)
        assertTrue(body.contains("\"santimentQuota\":{"), body)
        assertTrue(body.contains("\"remainingMonth\":12500"), body)
        assertTrue(body.contains("\"remainingHour\":3800"), body)
        assertTrue(body.contains("\"remainingMinute\":97"), body)
        assertTrue(body.contains("\"softDegradeActive\":false"), body)
    }

    @Test
    fun `unknown path returns 404 via default JDK handler`() {
        val (code, _) = fetch("/does-not-exist")
        // JDK HttpServer returns 404 Not Found for paths without a context
        assertEquals(404, code)
    }

    private fun freshenAllWorkers() {
        for (spec in policy.readinessWorkers()) {
            heartbeat.recordAttempt(spec.name)
            heartbeat.recordSuccess(spec.name)
        }
    }

    @Suppress("UNUSED_PARAMETER") // kept for doc clarity on thresholds
    private fun thresholdFor(name: String): Duration =
        policy.readinessWorkers().firstOrNull { it.name == name }?.threshold ?: 1.minutes
}
