package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Durable record of one AI provider API call (ADR-001 §7.4).
 *
 * Persisted for three purposes:
 * 1. Restart-safe daily spend tracking — `totalCostSince(utcMidnight)` gates the cycle.
 * 2. Forensic replay — `payload` carries the full prompt and raw response.
 * 3. Phase 3 self-teaching — `cycleId` + `symbol` + `timestamp` back-correlate audits with decisions.
 *
 * No `decisionId` field: provider calls happen before `DecisionEngine.evaluate()`, so the
 * decision id isn't available at audit-write time.
 */
@Serializable
data class AiCallAudit(
    val id: String,
    val cycleId: String,
    val provider: String,
    val modelId: String,
    val symbol: String,
    val promptHash: String,
    val promptExcerpt: String,
    val responseExcerpt: String,
    val payload: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val thinkingTokens: Int?,
    val costUsd: Double,
    val latencyMs: Long,
    val status: AiCallStatus,
    val errorMessage: String?,
    val timestamp: Instant,
)

enum class AiCallStatus {
    SUCCESS,
    FAILED,
    TIMEOUT,
    RATE_LIMITED,
    MALFORMED_RESPONSE,
    MODEL_NOT_FOUND,
}
