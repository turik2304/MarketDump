package com.marketdump.core.model

/**
 * Stable identifier for a [MarketEvent] variant as persisted in the
 * `market_events.event_type` column.
 *
 * [wire] is the EXACT stored string; it must stay in lock-step with the
 * `eventType()` mapping in `ExposedMarketEventRepository`. Keeping the wire
 * value explicit (rather than relying on [Enum.name]) decouples the column
 * contract from the Kotlin identifier so a future rename can't silently
 * change stored/queried values.
 */
enum class MarketEventType(val wire: String) {
    PRICE_UPDATE("PRICE_UPDATE"),
    ON_CHAIN_METRIC("ON_CHAIN_METRIC"),
    NEWS_SIGNAL("NEWS_SIGNAL"),
    SOCIAL_METRIC("SOCIAL_METRIC"),
    CANDLE_UPDATE("CANDLE_UPDATE"),
    LIQUIDATION_EVENT("LIQUIDATION_EVENT"),
    DERIVATIVE_METRIC("DERIVATIVE_METRIC"),
}
