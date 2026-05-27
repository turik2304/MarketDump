package com.marketdump.core.api

import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Snapshot of Santiment API quota at the moment of the last response observed by
 * the GraphQL client. All numeric fields are nullable because Santiment only
 * returns them on certain responses, and a missing header should never crash the
 * request path.
 *
 * Sourced from `x-ratelimit-*` response headers (see
 * https://academy.santiment.net/sanapi/rate-limits/). Never reconstructed from
 * local call counts — that would double-count batched aliases.
 */
data class SantimentQuotaSnapshot(
    val remainingMonth: Int?,
    val remainingHour: Int?,
    val remainingMinute: Int?,
    val resetMonth: Instant?,
    val resetHour: Instant?,
    val resetMinute: Instant?,
    val retryAfter: Duration?,
    val softDegradeActive: Boolean,
    val updatedAt: Instant?,
) {
    companion object {
        val EMPTY = SantimentQuotaSnapshot(
            remainingMonth = null,
            remainingHour = null,
            remainingMinute = null,
            resetMonth = null,
            resetHour = null,
            resetMinute = null,
            retryAfter = null,
            softDegradeActive = false,
            updatedAt = null,
        )
    }
}

/**
 * Read-only core port for components that need to observe Santiment quota
 * pressure (e.g., [com.marketdump.core.api.MetricPoller]-style throttle hooks,
 * `/status` endpoint). Implementations live in the `santiment` module.
 */
interface SantimentQuotaState {
    fun snapshot(): SantimentQuotaSnapshot
}
