package com.marketdump.app

import com.marketdump.core.health.WorkerHeartbeat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkerLoopTest {

    private class FakeHeartbeat : WorkerHeartbeat {
        val started = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val successes = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, Throwable>>()
        override fun recordStarted(worker: String) { started += worker }
        override fun recordAttempt(worker: String) { attempts += worker }
        override fun recordSuccess(worker: String) { successes += worker }
        override fun recordFailure(worker: String, error: Throwable) { failures += worker to error }
    }

    // Each test uses a standalone supervised scope on the test scheduler; the no-op CoroutineExceptionHandler
    // swallows the uncaught throwable that launchMonitoredJob lets propagate (it only OBSERVES termination via
    // invokeOnCompletion), so a "fatal" test doesn't fail the surrounding runTest.

    @Test
    fun `records a start heartbeat immediately at launch`() = runTest {
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        launchMonitoredJob(scope, "w", hb, null) { /* no-op */ }
        assertEquals(listOf("w"), hb.started)
        scope.cancel()
    }

    @Test
    fun `a fatal throwable records a failure on termination`() = runTest {
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        val job = launchMonitoredJob(scope, "w", hb, null) { throw IllegalStateException("boom") }
        job.join()
        assertEquals(1, hb.failures.size)
        assertEquals("w", hb.failures.first().first)
        scope.cancel()
    }

    @Test
    fun `intentional shutdown (whole-scope cancel) does NOT record a failure`() = runTest {
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        val job = launchMonitoredJob(scope, "w", hb, null) { while (isActive) delay(1_000L) }
        scope.cancel() // stop()/shutdown tears down the whole scope → intentional
        job.join()
        assertTrue(hb.failures.isEmpty(), "intentional shutdown must not be recorded as a failure")
    }

    @Test
    fun `an unexpected single-job cancellation IS recorded as a failure`() = runTest {
        // The 2026-06-04 mode: a worker coroutine dies while the scope is still alive. That is NOT a
        // shutdown, so it must be fatal (Codex P0) — only a whole-scope teardown is intentional.
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        val job = launchMonitoredJob(scope, "w", hb, null) { while (isActive) delay(1_000L) }
        job.cancelAndJoin() // cancels only this job; scope stays active
        assertEquals(1, hb.failures.size, "a cancellation while the scope is alive is an unexpected death")
        scope.cancel()
    }

    @Test
    fun `an unexpected normal return is recorded as a failure`() = runTest {
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        val job = launchMonitoredJob(scope, "w", hb, null) { /* an infinite worker loop returning is unexpected */ }
        job.join()
        assertEquals(1, hb.failures.size)
        scope.cancel()
    }

    @Test
    fun `launchFixedDelayLoop runs the cycle repeatedly until cancelled`() = runTest {
        val hb = FakeHeartbeat()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })
        var cycles = 0
        val job = launchFixedDelayLoop(scope, "w", hb, null, intervalMillis = { 1_000L }) { cycles++ }
        testScheduler.advanceTimeBy(3_500L)
        testScheduler.runCurrent()
        job.cancel()
        assertTrue(cycles >= 3, "expected >=3 cycles, got $cycles")
        scope.cancel()
    }
}
