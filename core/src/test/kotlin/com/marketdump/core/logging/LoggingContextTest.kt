package com.marketdump.core.logging

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC

class LoggingContextTest {

    @AfterEach
    fun clearMdc() {
        MDC.clear()
    }

    @Test
    fun `withContext puts keys into MDC inside block`() = runTest {
        LoggingContext.withContext(
            LoggingContext.CYCLE_ID to "c-1",
            LoggingContext.SYMBOL to "BTCUSDT",
        ) {
            assertEquals("c-1", MDC.get(LoggingContext.CYCLE_ID))
            assertEquals("BTCUSDT", MDC.get(LoggingContext.SYMBOL))
        }
    }

    @Test
    fun `withContext drops null-valued pairs`() = runTest {
        LoggingContext.withContext(
            LoggingContext.CYCLE_ID to "c-2",
            LoggingContext.SYMBOL to null,
        ) {
            assertEquals("c-2", MDC.get(LoggingContext.CYCLE_ID))
            assertNull(MDC.get(LoggingContext.SYMBOL))
        }
    }

    @Test
    fun `nested withContext merges parent keys`() = runTest {
        LoggingContext.withContext(LoggingContext.CYCLE_ID to "c-3") {
            LoggingContext.withContext(LoggingContext.SYMBOL to "ETHUSDT") {
                assertEquals("c-3", MDC.get(LoggingContext.CYCLE_ID))
                assertEquals("ETHUSDT", MDC.get(LoggingContext.SYMBOL))
            }
            // Symbol scope exited; cycle remains.
            assertEquals("c-3", MDC.get(LoggingContext.CYCLE_ID))
            assertNull(MDC.get(LoggingContext.SYMBOL))
        }
    }

    @Test
    fun `MDC propagates across coroutineScope - launch children`() = runTest {
        val seen = mutableListOf<String?>()
        LoggingContext.withContext(LoggingContext.CYCLE_ID to "c-4") {
            coroutineScope {
                repeat(3) {
                    launch { seen += MDC.get(LoggingContext.CYCLE_ID) }
                }
            }
        }
        assertEquals(listOf("c-4", "c-4", "c-4"), seen)
    }

    @Test
    fun `MDC propagates across async fanout from coroutineScope`() = runTest {
        val cycleIds = LoggingContext.withContext(LoggingContext.CYCLE_ID to "c-5") {
            coroutineScope {
                (0 until 4).map {
                    async { MDC.get(LoggingContext.CYCLE_ID) }
                }.awaitAll()
            }
        }
        assertTrue(cycleIds.all { it == "c-5" })
    }

    @Test
    fun `MDC propagates across withContext switch`() = runTest {
        val captured = LoggingContext.withContext(LoggingContext.CYCLE_ID to "c-6") {
            withContext(kotlinx.coroutines.Dispatchers.Default + MDCContext()) {
                MDC.get(LoggingContext.CYCLE_ID)
            }
        }
        assertEquals("c-6", captured)
    }

    @Test
    fun `external scope without MDCContext drops parent MDC - documents Bug 2 root cause`() = runTest {
        // Reproduces the AnalysisCycleWorker Bug 2 scenario: a long-lived scope field
        // launched WITHOUT MDCContext() does NOT inherit the calling coroutine's MDC.
        val externalScope = CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val captured = LoggingContext.withContext(LoggingContext.CYCLE_ID to "c-7") {
            externalScope.async { MDC.get(LoggingContext.CYCLE_ID) }.await()
        }
        // Asserting null here documents WHY the fix uses local coroutineScope + async(MDCContext()).
        assertNull(captured)
    }
}
