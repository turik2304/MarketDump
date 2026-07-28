package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Shared business policy models used across risk, execution, and decision layers.
 */


/**
 * Current fallback state representing an active operating constraint (ADR-001 §10.2).
 */
@Serializable
data class FallbackState(
    val mode: FallbackMode,
    val trigger: FallbackTrigger? = null,
    val activatedAt: Instant? = null,
    val expiresAt: Instant? = null,
    val description: String = "",
)
