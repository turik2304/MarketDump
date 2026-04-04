package com.marketdump.core.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Unified event model emitted by all collectors and consumed by storage, analysis, and strategy layers.
 *
 * Variants:
 * - `PriceUpdate`: real-time ticker snapshot
 * - `OnChainMetric`: on-chain or derived analytics metric
 * - `NewsSignal`: parsed news or messaging signal
 * - `SocialMetric`: social platform activity snapshot
 * - `CandleUpdate`: OHLCV candle update
 * - `LiquidationEvent`: derivatives liquidation event
 * - `DerivativeMetric`: funding and open interest snapshot
 */
@Serializable
sealed interface MarketEvent {
    val id: String
    val timestamp: Instant
    val source: DataSource

    /**
     * Current market price and 24h context for a symbol.
     */
    @Serializable
    data class PriceUpdate(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val price: Double,
        val volume24h: Double,
        val changePercent24h: Double,
    ) : MarketEvent

    /**
     * On-chain, valuation, or derived analytics value for a symbol.
     */
    @Serializable
    data class OnChainMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val metricName: String,
        val value: Double,
        val metadata: Map<String, String> = emptyMap(),
    ) : MarketEvent

    /**
     * News-like event from Telegram or other interpreted text sources.
     */
    @Serializable
    data class NewsSignal(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val title: String,
        val content: String,
        val sentiment: Sentiment? = null,
        val relevanceScore: Double? = null,
        val tags: List<String> = emptyList(),
        val symbols: List<String> = emptyList(),
    ) : MarketEvent

    /**
     * Social activity metric for a symbol and platform.
     */
    @Serializable
    data class SocialMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val platform: String,
        val volume: Long,
        val sentiment: Sentiment? = null,
    ) : MarketEvent

    /**
     * Open-high-low-close-volume candle snapshot.
     */
    @Serializable
    data class CandleUpdate(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val interval: String,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double,
        val confirmed: Boolean,
    ) : MarketEvent

    /**
     * Liquidation event emitted by the exchange.
     */
    @Serializable
    data class LiquidationEvent(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val side: String,
        val size: Double,
        val price: Double,
    ) : MarketEvent

    /**
     * Derivatives market snapshot such as funding and open interest.
     */
    @Serializable
    data class DerivativeMetric(
        override val id: String,
        override val timestamp: Instant,
        override val source: DataSource,
        val symbol: String,
        val fundingRate: Double,
        val openInterest: Double,
        val openInterestValue: Double,
    ) : MarketEvent
}
