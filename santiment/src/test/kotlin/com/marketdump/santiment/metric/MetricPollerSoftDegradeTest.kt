package com.marketdump.santiment.metric

import com.marketdump.core.api.SantimentQuotaSnapshot
import com.marketdump.core.api.SantimentQuotaState
import com.marketdump.core.config.StaticTradingUniverse
import com.marketdump.santiment.client.CircuitBreaker
import com.marketdump.santiment.client.SantimentGraphQlClient
import io.ktor.client.HttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MetricPollerSoftDegradeTest {

    private class StubQuotaState(active: Boolean) : SantimentQuotaState {
        private val snapshot = SantimentQuotaSnapshot.EMPTY.copy(softDegradeActive = active)
        override fun snapshot(): SantimentQuotaSnapshot = snapshot
    }

    /**
     * The poller's only HTTP-touching code path is `pollOnce`; this test never
     * starts the poller, so the client is never used. We construct it just to
     * satisfy the constructor.
     */
    private fun pollerWithQuota(quota: SantimentQuotaState?): MetricPoller {
        val client = SantimentGraphQlClient(
            httpClient = HttpClient(),
            circuitBreaker = CircuitBreaker(),
            apiKey = "test",
        )
        return MetricPoller(
            client = client,
            cache = MetricCache(),
            tradingUniverse = StaticTradingUniverse,
            quotaState = quota,
        ) { _, _, _, _ -> /* no-op */ }
    }

    @Test
    fun `HOURLY interval downgrades to FOUR_HOURLY when soft-degrade active`() {
        val poller = pollerWithQuota(StubQuotaState(active = true))
        assertEquals(
            PollingFrequency.FOUR_HOURLY.intervalMs,
            poller.currentIntervalFor(PollingFrequency.HOURLY),
        )
    }

    @Test
    fun `HOURLY interval is unchanged when soft-degrade inactive`() {
        val poller = pollerWithQuota(StubQuotaState(active = false))
        assertEquals(
            PollingFrequency.HOURLY.intervalMs,
            poller.currentIntervalFor(PollingFrequency.HOURLY),
        )
    }

    @Test
    fun `FOUR_HOURLY and DAILY intervals unaffected by soft-degrade`() {
        val poller = pollerWithQuota(StubQuotaState(active = true))
        assertEquals(
            PollingFrequency.FOUR_HOURLY.intervalMs,
            poller.currentIntervalFor(PollingFrequency.FOUR_HOURLY),
        )
        assertEquals(
            PollingFrequency.DAILY.intervalMs,
            poller.currentIntervalFor(PollingFrequency.DAILY),
        )
    }

    @Test
    fun `null quota state leaves cadence unchanged`() {
        val poller = pollerWithQuota(null)
        assertEquals(
            PollingFrequency.HOURLY.intervalMs,
            poller.currentIntervalFor(PollingFrequency.HOURLY),
        )
    }
}
