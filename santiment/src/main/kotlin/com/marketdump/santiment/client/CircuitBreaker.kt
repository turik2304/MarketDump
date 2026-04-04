package com.marketdump.santiment.client

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal class CircuitBreaker(
    private val failureThreshold: Int = 5,
    private val cooldownDuration: kotlin.time.Duration = 30.minutes,
) {
    private val states = mutableMapOf<String, BreakerState>()

    suspend fun <T> execute(key: String, block: suspend () -> T): T {
        val state = states.getOrPut(key) { BreakerState() }

        when {
            state.isOpen && Clock.System.now() >= state.openedAt!! + cooldownDuration -> {
                state.halfOpen()
            }
            state.isOpen -> {
                throw CircuitOpenException(key, state.openedAt!! + cooldownDuration)
            }
        }

        return try {
            val result = block()
            state.recordSuccess()
            result
        } catch (e: Exception) {
            state.recordFailure(failureThreshold)
            throw e
        }
    }

    fun isOpen(key: String): Boolean = states[key]?.isOpen == true

    fun reset(key: String) {
        states.remove(key)
    }

    private class BreakerState {
        var consecutiveFailures: Int = 0
            private set
        var isOpen: Boolean = false
            private set
        var openedAt: Instant? = null
            private set

        fun recordSuccess() {
            consecutiveFailures = 0
            isOpen = false
            openedAt = null
        }

        fun recordFailure(threshold: Int) {
            consecutiveFailures++
            if (consecutiveFailures >= threshold) {
                isOpen = true
                openedAt = Clock.System.now()
            }
        }

        fun halfOpen() {
            isOpen = false
        }
    }
}

internal class CircuitOpenException(
    val key: String,
    val retryAfter: Instant,
) : RuntimeException("Circuit open for key '$key', retry after $retryAfter")
