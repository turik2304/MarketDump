package com.marketdump.core.coroutines

import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoroutineExceptionsTest {

    @Test
    fun `runSuspendCatching returns success value`() {
        assertEquals(42, runSuspendCatching { 42 }.getOrNull())
    }

    @Test
    fun `runSuspendCatching captures a non-cancellation throwable`() {
        assertTrue(runSuspendCatching { error("boom") }.isFailure)
    }

    @Test
    fun `runSuspendCatching rethrows CancellationException instead of swallowing it`() {
        assertThrows(CancellationException::class.java) {
            runSuspendCatching { throw CancellationException("cancel") }
        }
    }

    @Test
    fun `runSuspendCatching does NOT catch Error — it propagates to the supervision boundary`() {
        assertThrows(OutOfMemoryError::class.java) {
            runSuspendCatching { throw OutOfMemoryError("fatal") }
        }
    }

    @Test
    fun `rethrowIfCancellation rethrows only cancellation`() {
        // non-cancellation returns normally (caller handles it)
        rethrowIfCancellation(RuntimeException("ok to handle"))
        assertThrows(CancellationException::class.java) {
            rethrowIfCancellation(CancellationException("x"))
        }
    }
}
