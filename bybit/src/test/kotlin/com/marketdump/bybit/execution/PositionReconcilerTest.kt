package com.marketdump.bybit.execution

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.logging.TelemetryEmitter
import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.telemetry.Severity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the hygiene-P2 contract: reconciliation failures emit [TelemetryEmitter] events (they were
 * container-log-only before — invisible to the standing telemetry sweep). One event type,
 * `POSITION_RECONCILIATION_FAILED`, staged: `reconcile` = WARN (the known transient band is DNS),
 * `emergency_sl` = ERROR (a position we could not protect). Healthy cycles emit nothing.
 */
class PositionReconcilerTest {

    private val creds = BybitApiCredentials(BybitMode.DEMO, "k", "s", "test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val timeAck = """{"retCode":0,"retMsg":"OK","time":1700000000000}"""
    private val apiError = """{"retCode":10001,"retMsg":"boom","time":1700000000000}"""
    private val emptyListOk =
        """{"retCode":0,"retMsg":"OK","result":{"category":"linear","nextPageCursor":"","list":[]},"time":1700000000000}"""
    private val nakedLongPosition =
        """{"retCode":0,"retMsg":"OK","result":{"category":"linear","nextPageCursor":"","list":[
           {"symbol":"BTCUSDT","side":"Buy","size":"0.01","avgPrice":"60000","markPrice":"60000",
            "leverage":"10","unrealisedPnl":"0","cumRealisedPnl":"0","takeProfit":"","stopLoss":"",
            "liqPrice":"","positionIdx":0,"createdTime":"1700000000000","updatedTime":"1700000000000"}
           ]},"time":1700000000000}"""

    private class RecordingEmitter : TelemetryEmitter {
        data class Rec(val type: String, val severity: Severity, val attrs: Map<String, String>)
        val events = mutableListOf<Rec>()
        override fun event(
            eventType: String,
            severity: Severity,
            message: String,
            attrs: Map<String, String>,
            throwable: Throwable?,
            sampleRate: Int,
        ) {
            events += Rec(eventType, severity, attrs)
        }
    }

    private fun reconciler(emitter: RecordingEmitter, engine: MockEngine): PositionReconciler {
        val client = BybitRestClient(HttpClient(engine), creds)
        return PositionReconciler(client, PrivateAccountState(), InstrumentRegistry(client), heartbeat = null, telemetry = emitter)
    }

    @Test
    fun `failed positions read emits one WARN reconcile-stage event`() = runTest {
        val emitter = RecordingEmitter()
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") -> respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                else -> respond(apiError, HttpStatusCode.OK, jsonHeaders)
            }
        }
        reconciler(emitter, engine).reconcileOnce()

        assertEquals(1, emitter.events.size, "exactly one telemetry event for a failed reconcile pass")
        val e = emitter.events.single()
        assertEquals("POSITION_RECONCILIATION_FAILED", e.type)
        assertEquals(Severity.WARN, e.severity)
        assertEquals("reconcile", e.attrs["stage"])
        assertTrue(!e.attrs["exceptionClass"].isNullOrBlank(), "exceptionClass attr must be populated")
    }

    @Test
    fun `healthy empty reconcile emits nothing`() = runTest {
        val emitter = RecordingEmitter()
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") -> respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/position/list") -> respond(emptyListOk, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/order/realtime") -> respond(emptyListOk, HttpStatusCode.OK, jsonHeaders)
                else -> respond(emptyListOk, HttpStatusCode.OK, jsonHeaders)
            }
        }
        reconciler(emitter, engine).reconcileOnce()

        assertTrue(emitter.events.isEmpty(), "a healthy pass must not emit telemetry; got ${emitter.events}")
    }

    @Test
    fun `emergency SL set failure emits ERROR emergency_sl-stage event and the pass itself stays green`() = runTest {
        val emitter = RecordingEmitter()
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") -> respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/position/list") -> respond(nakedLongPosition, HttpStatusCode.OK, jsonHeaders)
                request.url.encodedPath.endsWith("/v5/order/realtime") -> respond(emptyListOk, HttpStatusCode.OK, jsonHeaders)
                // instruments-info AND trading-stop both fail — whichever throws first lands in the
                // emergency-SL catch; the outer pass must still complete without a reconcile-stage event.
                else -> respond(apiError, HttpStatusCode.OK, jsonHeaders)
            }
        }
        reconciler(emitter, engine).reconcileOnce()

        assertEquals(1, emitter.events.size, "exactly one telemetry event for the failed SL set; got ${emitter.events}")
        val e = emitter.events.single()
        assertEquals("POSITION_RECONCILIATION_FAILED", e.type)
        assertEquals(Severity.ERROR, e.severity)
        assertEquals("emergency_sl", e.attrs["stage"])
        assertEquals("BTCUSDT", e.attrs["symbol"])
    }
}
