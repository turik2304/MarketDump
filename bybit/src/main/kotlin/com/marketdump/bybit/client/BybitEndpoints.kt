package com.marketdump.bybit.client

import com.marketdump.core.model.BybitMode

/**
 * URL routing for Bybit API endpoints based on [BybitMode] (Demo vs Production).
 *
 * Demo mode uses real public market data (same public WS as production)
 * but separate REST and private WS endpoints with virtual funds.
 */
internal object BybitEndpoints {

    fun restBaseUrl(mode: BybitMode): String = when (mode) {
        BybitMode.DEMO -> "https://api-demo.bybit.com"
        BybitMode.PRODUCTION -> "https://api.bybit.com"
    }

    fun wsPublicLinear(): String = "wss://stream.bybit.com/v5/public/linear"

    fun wsPrivate(mode: BybitMode): String = when (mode) {
        BybitMode.DEMO -> "wss://stream-demo.bybit.com/v5/private"
        BybitMode.PRODUCTION -> "wss://stream.bybit.com/v5/private"
    }
}
