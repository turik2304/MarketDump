package com.marketdump.app

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.MarketEventRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.AnalysisContext
import com.marketdump.core.model.AnalysisMarketSnapshot
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.MarketEventType
import com.marketdump.core.model.MarketStructure
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.math.sqrt
import kotlin.time.Clock
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Builds the enriched [AnalysisContext] for one symbol at analysis time.
 *
 * Replaces the legacy `findRecent(symbol, limit=200)` flat-tick dump (~2 min of
 * raw price ticks, no candles/structure) — the root cause of context starvation
 * that kept every provider at NEUTRAL — with:
 *  - multi-timeframe CONFIRMED candles fetched on demand via [KlineProvider]
 *    (1m/5m/1h/4h): timing + regime structure the providers kept asking for;
 *  - small curated per-type windows (news/social) via [MarketEventRepository.findRecentByType],
 *    NOT a 200-tick firehose that drowns sparse candles;
 *  - a cheap, locally-computed [MarketStructure] summary;
 *  - a guaranteed latest price for downstream entry pricing — synthesized from the
 *    newest candle close when no real PriceUpdate tick exists, so the decision
 *    engine and non_action recording keep working.
 *
 * Each remote/DB read degrades independently (logged + empty) so one failing
 * timeframe never aborts the whole symbol's analysis.
 */
internal class AnalysisContextBuilder(
    private val marketEventRepo: MarketEventRepository,
    private val klineProvider: KlineProvider,
    private val config: AppConfig,
    private val clock: () -> Instant = { Clock.System.now() },
) {
    /**
     * Output of [build]: the per-provider [context] plus [decisionEvents] — the
     * events list consumed by the decision engine, guaranteed to carry a
     * PriceUpdate for the symbol when any price (tick or candle) is known.
     */
    data class AnalysisInputs(
        val context: AnalysisContext,
        val decisionEvents: List<MarketEvent>,
    ) {
        /**
         * True when the symbol carries anything worth sending to the AI: candles, a known price, any
         * curated derivative/liquidation/on-chain window, or curated recent events. Lets the worker
         * skip a symbol only when it is genuinely data-empty (not merely raw-tick-empty).
         */
        val hasMarketData: Boolean
            get() {
                if (context.recentEvents.isNotEmpty()) return true
                val s = context.marketSnapshot ?: return false
                return s.candlesByInterval.isNotEmpty() ||
                    s.latestPrice != null ||
                    s.derivativesRecent.isNotEmpty() ||
                    s.liquidationsRecent.isNotEmpty() ||
                    s.onChainRecent.isNotEmpty()
            }
    }

    suspend fun build(
        symbol: String,
        openPositions: List<Position>,
        balance: PortfolioBalance?,
        fallbacks: List<FallbackState>,
        cycleId: String,
    ): AnalysisInputs = coroutineScope {
        // All reads issued concurrently; each degrades independently.
        val klineJobs = KLINE_WINDOWS.map { (interval, limit) ->
            interval to async { fetchKlines(symbol, interval, limit) }
        }
        val priceJob = async { findByType(symbol, MarketEventType.PRICE_UPDATE, PRICE_WINDOW) }
        val derivJob = async { findByType(symbol, MarketEventType.DERIVATIVE_METRIC, EVENT_WINDOW) }
        val liqJob = async { findByType(symbol, MarketEventType.LIQUIDATION_EVENT, EVENT_WINDOW) }
        // santimentEnabled=false ⇒ NO on-chain query at all (the repository is never invoked): stored
        // history must not become a zombie input to prompts/hasMarketData after a subscription cancel
        // (ledger §"Santiment / AI-consensus challenge" — findRecentByType has no age cutoff).
        val onChainJob = async {
            if (config.santimentEnabled) findByType(symbol, MarketEventType.ON_CHAIN_METRIC, EVENT_WINDOW) else emptyList()
        }
        val newsJob = async { findByType(symbol, MarketEventType.NEWS_SIGNAL, SIGNAL_WINDOW) }
        val socialJob = async { findByType(symbol, MarketEventType.SOCIAL_METRIC, SIGNAL_WINDOW) }

        val candlesByInterval = klineJobs
            .associate { (interval, job) -> interval to job.await() }
            .filterValues { it.isNotEmpty() }

        val priceUpdates = priceJob.await().filterIsInstance<MarketEvent.PriceUpdate>()
        val derivatives = derivJob.await().filterIsInstance<MarketEvent.DerivativeMetric>()
        val liquidations = liqJob.await().filterIsInstance<MarketEvent.LiquidationEvent>()
        val onChain = onChainJob.await().filterIsInstance<MarketEvent.OnChainMetric>()
        val news = newsJob.await().filterIsInstance<MarketEvent.NewsSignal>()
        val social = socialJob.await().filterIsInstance<MarketEvent.SocialMetric>()

        // Latest price: newest real tick, else the newest candle close (finest timeframe first).
        val latestTick = priceUpdates.maxByOrNull { it.timestamp }
        val priceCandle = if (latestTick == null) newestPriceCandle(candlesByInterval) else null
        val latestPrice = latestTick?.price ?: priceCandle?.close

        val snapshot = AnalysisMarketSnapshot(
            latestPrice = latestPrice,
            candlesByInterval = candlesByInterval,
            derivativesRecent = derivatives,
            liquidationsRecent = liquidations,
            onChainRecent = onChain,
            structure = computeStructure(candlesByInterval),
        )

        // recentEvents for the AI = qualitative signals NOT already carried by the
        // snapshot (news + social), newest-first and capped. The 200-tick price dump is gone.
        val recentEvents: List<MarketEvent> = (news + social)
            .sortedByDescending { it.timestamp }
            .take(RECENT_EVENTS_CAP)

        val context = AnalysisContext(
            symbol = symbol,
            timestamp = clock(),
            recentEvents = recentEvents,
            openPositions = openPositions,
            portfolioBalance = balance,
            autonomyPhase = config.operatingPhase,
            activeFallbacks = fallbacks,
            cycleId = cycleId,
            marketSnapshot = snapshot,
        )

        // Guarantee a PriceUpdate for entry pricing. Prefer real ticks; otherwise synthesize a
        // transient (non-persisted) tick from the newest candle close so DecisionEngineImpl can
        // still compute an entry/hypothetical-entry price.
        val decisionEvents: List<MarketEvent> = when {
            priceUpdates.isNotEmpty() -> priceUpdates
            priceCandle != null -> listOf(syntheticPriceUpdate(symbol, priceCandle))
            else -> emptyList()
        }

        AnalysisInputs(context = context, decisionEvents = decisionEvents)
    }

    private suspend fun fetchKlines(symbol: String, interval: String, limit: Int): List<MarketEvent.CandleUpdate> =
        runCatching { klineProvider.getKlines(symbol, interval, limit) }
            .getOrElse {
                logger.warn(it) { "Kline fetch failed for $symbol interval=$interval — degrading this timeframe" }
                emptyList()
            }

    private suspend fun findByType(symbol: String, type: MarketEventType, limit: Int): List<MarketEvent> =
        runCatching { marketEventRepo.findRecentByType(symbol, type, limit) }
            .getOrElse {
                logger.warn(it) { "findRecentByType failed for $symbol type=$type — degrading" }
                emptyList()
            }

    /** Newest candle for "current price", preferring the finest timeframe. Lists are oldest→newest. */
    private fun newestPriceCandle(
        candlesByInterval: Map<String, List<MarketEvent.CandleUpdate>>,
    ): MarketEvent.CandleUpdate? {
        for (interval in PRICE_FALLBACK_INTERVALS) {
            candlesByInterval[interval]?.lastOrNull()?.let { return it }
        }
        return candlesByInterval.values.flatten().maxByOrNull { it.timestamp }
    }

    private fun syntheticPriceUpdate(symbol: String, candle: MarketEvent.CandleUpdate): MarketEvent.PriceUpdate =
        MarketEvent.PriceUpdate(
            id = "synthetic_price_${symbol}_${candle.timestamp.toEpochMilliseconds()}",
            timestamp = candle.timestamp,
            source = DataSource.INTERNAL,
            symbol = symbol,
            price = candle.close,
            volume24h = 0.0,
            changePercent24h = 0.0,
        )

    /** Structure over the longest available regime timeframe first; null if too few candles. */
    private fun computeStructure(
        candlesByInterval: Map<String, List<MarketEvent.CandleUpdate>>,
    ): MarketStructure? {
        for (interval in STRUCTURE_INTERVALS) {
            val candles = candlesByInterval[interval] ?: continue
            if (candles.size < 2) continue
            return structureOf(interval, candles)
        }
        return null
    }

    private fun structureOf(interval: String, candles: List<MarketEvent.CandleUpdate>): MarketStructure {
        val closes = candles.map { it.close }
        val recentHigh = candles.maxOf { it.high }
        val recentLow = candles.minOf { it.low }
        val meanClose = closes.average()
        val slope = leastSquaresSlope(closes)
        return MarketStructure(
            referenceInterval = interval,
            candleCount = candles.size,
            returnPercent = pctChange(closes.first(), closes.last()),
            trendSlopePercent = if (meanClose != 0.0) slope / meanClose * 100 else 0.0,
            recentHigh = recentHigh,
            recentLow = recentLow,
            support = recentLow,
            resistance = recentHigh,
            volatilityPercent = closeToCloseVolatility(closes) * 100,
            rangePercent = if (recentLow != 0.0) (recentHigh - recentLow) / recentLow * 100 else 0.0,
        )
    }

    private fun pctChange(from: Double, to: Double): Double =
        if (from != 0.0) (to - from) / from * 100 else 0.0

    private fun closeToCloseVolatility(closes: List<Double>): Double {
        if (closes.size < 2) return 0.0
        val returns = closes.zipWithNext { a, b -> if (a != 0.0) (b - a) / a else 0.0 }
        val mean = returns.average()
        val variance = returns.sumOf { (it - mean) * (it - mean) } / returns.size
        return sqrt(variance)
    }

    private fun leastSquaresSlope(closes: List<Double>): Double {
        val n = closes.size
        if (n < 2) return 0.0
        val xMean = (n - 1) / 2.0
        val yMean = closes.average()
        var num = 0.0
        var den = 0.0
        for (i in 0 until n) {
            val dx = i - xMean
            num += dx * (closes[i] - yMean)
            den += dx * dx
        }
        return if (den != 0.0) num / den else 0.0
    }

    private companion object {
        // Exchange interval code → lookback (candle count). 1m/5m for timing, 1h/4h for regime.
        val KLINE_WINDOWS = listOf("1" to 60, "5" to 48, "60" to 48, "240" to 42)
        // Structure computed from the longest available regime timeframe first.
        val STRUCTURE_INTERVALS = listOf("240", "60", "5", "1")
        // Current-price fallback prefers the finest timeframe.
        val PRICE_FALLBACK_INTERVALS = listOf("1", "5", "60", "240")
        const val PRICE_WINDOW = 5
        const val EVENT_WINDOW = 20
        const val SIGNAL_WINDOW = 10
        const val RECENT_EVENTS_CAP = 20
    }
}
