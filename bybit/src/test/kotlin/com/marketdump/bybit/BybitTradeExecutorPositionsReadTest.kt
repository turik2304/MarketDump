package com.marketdump.bybit

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.bybit.market.InstrumentRegistry
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.PortfolioBalance
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the fail-closed positions-read contract: a FAILED exchange read must surface, never be silently
 * collapsed to "flat". [BybitTradeExecutorImpl.getOpenPositionsOrNull] returns null on a failed read, while
 * [BybitTradeExecutorImpl.getOpenPositions] THROWS — so a safety-sensitive caller can never mistake a
 * transient error for "no open positions" (which under Bybit one-way mode would let it open and unintentionally
 * average into a live position).
 */
class BybitTradeExecutorPositionsReadTest {

    private val creds = BybitApiCredentials(BybitMode.DEMO, "k", "s", "test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val timeAck = """{"retCode":0,"retMsg":"OK","time":1700000000000}"""
    private val positionsError = """{"retCode":10001,"retMsg":"boom","time":1700000000000}"""

    /** MockEngine where the positions read fails (non-zero retCode → BybitApiException). */
    private fun failingExecutor(): BybitTradeExecutorImpl {
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/v5/market/time") ->
                    respond(timeAck, HttpStatusCode.OK, jsonHeaders)
                else -> respond(positionsError, HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)
        return BybitTradeExecutorImpl(client, InstrumentRegistry(client))
    }

    @Test
    fun `getOpenPositionsOrNull returns null on a failed positions read`() = runTest {
        assertNull(
            failingExecutor().getOpenPositionsOrNull(),
            "a failed read must return null (not empty) so callers can tell it apart from a confirmed-flat account",
        )
    }

    @Test
    fun `getOpenPositions throws on a failed positions read - never silently flat`() = runTest {
        val thrown = runCatching { failingExecutor().getOpenPositions() }.exceptionOrNull()
        assertTrue(
            thrown is IllegalStateException,
            "getOpenPositions must THROW on a failed read, not collapse to an empty (false-flat) list; was $thrown",
        )
    }

    /**
     * MockEngine that responds OK to the clock-sync pre-flight, then SUSPENDS (awaitCancellation) on the
     * target endpoint — so the caller can be cancelled while suspended INSIDE that specific REST call (not
     * during clock-sync), precisely exercising the target method's own broad catch.
     */
    private fun cancellingExecutor(started: CompletableDeferred<Unit>, targetPathSuffix: String): BybitTradeExecutorImpl {
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith(targetPathSuffix) -> {
                    started.complete(Unit)
                    awaitCancellation() // suspend until cancelled — never returns a response
                }
                else -> respond(timeAck, HttpStatusCode.OK, jsonHeaders) // clock-sync (etc.) succeeds
            }
        }
        val client = BybitRestClient(HttpClient(engine), creds)
        return BybitTradeExecutorImpl(client, InstrumentRegistry(client))
    }

    @Test
    fun `getBalance propagates CancellationException instead of swallowing it into a zero balance`() = runTest {
        val started = CompletableDeferred<Unit>()
        val executor = cancellingExecutor(started, "/v5/account/wallet-balance")

        var balance: PortfolioBalance? = null
        val job = launch { balance = executor.getBalance() }
        started.await() // suspended inside getBalance's wallet-balance call (clock-sync already succeeded)
        job.cancel()
        job.join()

        // With rethrowIfCancellation the cancellation propagates → the job is cancelled and getBalance never
        // returns. WITHOUT it, the broad catch(Exception) would swallow the CancellationException and return
        // PortfolioBalance(0,0) — the job would complete normally with a non-null balance (the bug).
        assertTrue(job.isCancelled, "getBalance must propagate CancellationException (job must be cancelled)")
        assertNull(balance, "getBalance must NOT swallow cancellation into a zero balance")
    }

    @Test
    fun `getOpenPositionsOrNull propagates CancellationException instead of swallowing it into null`() = runTest {
        val started = CompletableDeferred<Unit>()
        val executor = cancellingExecutor(started, "/v5/position/list")

        var completedNormally = false
        val job = launch { executor.getOpenPositionsOrNull(); completedNormally = true }
        started.await() // suspended inside the positions read
        job.cancel()
        job.join()

        // null is ambiguous here (cancelled→never returns vs swallowed→returns null), so assert on the
        // completion signal: cancellation must propagate, never be swallowed into a normal null return.
        assertTrue(job.isCancelled, "getOpenPositionsOrNull must propagate cancellation (job must be cancelled)")
        assertFalse(completedNormally, "getOpenPositionsOrNull must NOT swallow cancellation into a normal null return")
    }
}
