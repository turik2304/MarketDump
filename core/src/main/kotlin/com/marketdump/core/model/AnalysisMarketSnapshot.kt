package com.marketdump.core.model

import kotlinx.serialization.Serializable

/**
 * Point-in-time market snapshot attached to [AnalysisContext], assembled on
 * demand at analysis time by `AnalysisContextBuilder` (NOT persisted).
 *
 * It gives the AI higher-timeframe candle structure plus small curated windows
 * of recent derivatives / liquidations / on-chain context — the signal the flat
 * 200-tick `recentEvents` window (~2 min of price ticks) could never carry.
 *
 * Strict-`@Serializable`, additive & fully defaulted so existing
 * [AnalysisContext] constructors and tests keep compiling. Matches the plain
 * (no-`@SerialName`) property-name style of [AnalysisContext].
 */
@Serializable
data class AnalysisMarketSnapshot(
    /** Latest traded price (most recent PriceUpdate close); null if none seen. */
    val latestPrice: Double? = null,
    /**
     * Confirmed OHLCV candles per exchange interval code (e.g. "1","5","60","240"),
     * each list OLDEST→NEWEST.
     */
    val candlesByInterval: Map<String, List<MarketEvent.CandleUpdate>> = emptyMap(),
    /** Recent funding / open-interest snapshots, NEWEST→OLDEST. */
    val derivativesRecent: List<MarketEvent.DerivativeMetric> = emptyList(),
    /** Recent liquidations, NEWEST→OLDEST. */
    val liquidationsRecent: List<MarketEvent.LiquidationEvent> = emptyList(),
    /** Recent on-chain / social metrics, NEWEST→OLDEST. */
    val onChainRecent: List<MarketEvent.OnChainMetric> = emptyList(),
    /** Locally-computed structure over a reference timeframe; null if too few candles. */
    val structure: MarketStructure? = null,
)

/**
 * Cheap, locally-computed technical summary over one reference timeframe — no TA
 * library, derived directly from the candle window. All `*Percent` fields are in
 * percent units (e.g. `1.5` == 1.5%).
 */
@Serializable
data class MarketStructure(
    /** Exchange interval code the structure was computed from (e.g. "240"). */
    val referenceInterval: String,
    /** Number of candles used. */
    val candleCount: Int,
    /** Close-to-close return over the window, percent. */
    val returnPercent: Double,
    /** Net drift per candle from a least-squares fit on closes, percent of mean close. */
    val trendSlopePercent: Double,
    /** Highest high in the window. */
    val recentHigh: Double,
    /** Lowest low in the window. */
    val recentLow: Double,
    /** Approximate support (recent low). */
    val support: Double,
    /** Approximate resistance (recent high). */
    val resistance: Double,
    /** Stdev of close-to-close returns, percent. */
    val volatilityPercent: Double,
    /** (high - low) / low over the window, percent. */
    val rangePercent: Double,
)
