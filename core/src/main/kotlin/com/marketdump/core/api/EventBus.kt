package com.marketdump.core.api

import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.flow.SharedFlow

/**
 * Application-wide event distribution channel for normalized market data.
 */
interface EventBus {
    suspend fun publish(event: MarketEvent)

    suspend fun publishAll(events: Iterable<MarketEvent>)

    fun events(): SharedFlow<MarketEvent>
}
