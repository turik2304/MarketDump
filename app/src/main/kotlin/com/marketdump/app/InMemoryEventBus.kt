package com.marketdump.app

import com.marketdump.core.api.EventBus
import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal class InMemoryEventBus : EventBus {

    private val _events = MutableSharedFlow<MarketEvent>(extraBufferCapacity = 256)

    override suspend fun publish(event: MarketEvent) {
        _events.emit(event)
    }

    override suspend fun publishAll(events: Iterable<MarketEvent>) {
        events.forEach { _events.emit(it) }
    }

    override fun events(): SharedFlow<MarketEvent> = _events.asSharedFlow()
}
