package com.marketdump.app

import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType

/** Maps a [MarketEvent] to its [MarketEventType] so repository fakes can filter [findRecentByType]. */
internal fun MarketEvent.matchesType(type: MarketEventType): Boolean = when (type) {
    MarketEventType.PRICE_UPDATE -> this is MarketEvent.PriceUpdate
    MarketEventType.ON_CHAIN_METRIC -> this is MarketEvent.OnChainMetric
    MarketEventType.NEWS_SIGNAL -> this is MarketEvent.NewsSignal
    MarketEventType.SOCIAL_METRIC -> this is MarketEvent.SocialMetric
    MarketEventType.CANDLE_UPDATE -> this is MarketEvent.CandleUpdate
    MarketEventType.LIQUIDATION_EVENT -> this is MarketEvent.LiquidationEvent
    MarketEventType.DERIVATIVE_METRIC -> this is MarketEvent.DerivativeMetric
}
