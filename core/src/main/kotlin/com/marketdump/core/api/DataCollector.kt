package com.marketdump.core.api

import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import kotlinx.coroutines.flow.SharedFlow

/**
 * Source-specific collector that emits normalized `MarketEvent` values.
 */
interface DataCollector {
    val source: DataSource

    suspend fun start()

    suspend fun stop()

    fun events(): SharedFlow<MarketEvent>
}
