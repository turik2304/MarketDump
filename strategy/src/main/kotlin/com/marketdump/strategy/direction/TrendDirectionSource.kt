package com.marketdump.strategy.direction

import com.marketdump.core.api.DirectionResolution
import com.marketdump.core.api.DirectionSource
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionContext
import com.marketdump.core.model.DirectionSourceKind
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.TimeHorizon
import com.marketdump.core.model.TrendVariant
import com.marketdump.strategy.TrendDirectionRule
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

/**
 * The v2 mechanical trend rule as a [DirectionSource]: direction = sign of the confirmed-only
 * 4h least-squares slope (optionally 1d-agreement-gated), veto below the configured |slope|
 * floor. Consumes NO AI analysis ([requiresProviderAnalysis] = false) — selecting this source
 * removes providers from the trade path entirely.
 *
 * Kline handling: this source OWNS its candle fetch (4h + optional 1d straight from
 * [KlineProvider]) rather than reading the cycle's `marketSnapshot` — the snapshot's structure
 * slope includes the forming candle and feeds AI prompts, while [TrendDirectionRule] requires
 * the replay-parity confirmed-only window. `AnalysisContextBuilder.KLINE_WINDOWS` is
 * deliberately untouched (AI prompts stay byte-identical while the committee runs).
 *
 * NoDirection mapping drives the worker's three-case non_actions semantics through its
 * existing "persist only with a hypothetical entry price" gate:
 *  - insufficient history / exact flat → NO entry price (evaluation row only — there is no
 *    LONG/SHORT counterfactual to score);
 *  - floor veto / daily disagreement → pre-veto 4h direction + entry price (a scoreable
 *    restraint counterfactual, exactly like a committee gate rejection).
 *
 * Failure policy: kline fetch errors fail CLOSED to insufficient-history (never a fabricated
 * direction); coroutine cancellation always propagates.
 */
internal class TrendDirectionSource(
    private val config: AppConfig,
    private val klineProvider: KlineProvider,
    private val clock: Clock = Clock.System,
) : DirectionSource {

    override val kind: DirectionSourceKind = DirectionSourceKind.TREND
    override val requiresProviderAnalysis: Boolean = false

    override suspend fun resolve(context: DecisionContext): DirectionResolution {
        val symbol = context.symbol
        val asOfMs = clock.now().toEpochMilliseconds()

        val candles4h = fetchOrEmpty(symbol, INTERVAL_4H)
        val candles1d = if (config.trendVariant == TrendVariant.FOUR_HOUR_DAILY_AGREEMENT) {
            fetchOrEmpty(symbol, INTERVAL_1D)
        } else {
            emptyList()
        }

        val eval = TrendDirectionRule.evaluate(
            candles4h = candles4h,
            candles1d = candles1d,
            asOfMs = asOfMs,
            variant = config.trendVariant,
            minAbsSlopePct = config.trendMinAbsSlopePct,
        )

        val evidence = buildMap {
            eval.slope4hPct?.let { put(EVIDENCE_SLOPE_4H, it) }
            eval.slope1dPct?.let { put(EVIDENCE_SLOPE_1D, it) }
            put(EVIDENCE_SLOPE_FLOOR, config.trendMinAbsSlopePct)
        }

        val direction = eval.direction
        if (direction == null) {
            val reason = eval.reason!!
            // Only a VETOED directional read (floor / daily disagreement) is a scoreable
            // counterfactual; no-read cases carry no entry so the worker persists no non_action.
            val vetoed = reason == TrendDirectionRule.NoDirectionReason.BELOW_SLOPE_FLOOR ||
                reason == TrendDirectionRule.NoDirectionReason.DAILY_DISAGREEMENT
            return DirectionResolution.NoDirection(
                source = kind,
                reason = reason.wire,
                consideredDirection = if (vetoed) TrendDirectionRule.directionOf(eval.slope4hPct) else null,
                score = null, // trend carries NO confidence; slope strength is directionStrength below
                hypotheticalEntryPrice = if (vetoed) latestPrice(context)?.takeIf { it > 0.0 } else null,
                directionStrength = eval.slope4hPct?.let { abs(it) },
                featureAsOfMs = asOfMs,
                evidence = evidence,
            )
        }

        val slope4h = eval.slope4hPct!!
        return DirectionResolution.Directional(
            source = kind,
            direction = direction,
            score = abs(slope4h),
            consensusRatio = null, // single-rule source — no committee consensus to report
            // The slope floor IS the trend source's reversal bar: a resolution that passed the
            // floor may reverse a held position (never compared against the committee's 0.75).
            reversalEligible = true,
            rationale = buildString {
                append("TREND_4H: least-squares 4h slope ")
                append("%.4f".format(slope4h))
                append("%/candle over ${TrendDirectionRule.SLOPE_WINDOW} confirmed candles")
                eval.slope1dPct?.let { append("; 1d agreement slope ${"%.4f".format(it)}%/candle") }
                if (config.trendMinAbsSlopePct > 0.0) append("; floor ${config.trendMinAbsSlopePct}%")
            },
            ruleIds = if (eval.slope1dPct != null) listOf(RULE_4H, RULE_1D_AGREEMENT) else listOf(RULE_4H),
            timeHorizon = TimeHorizon.MEDIUM,
            featureAsOfMs = asOfMs,
            evidence = evidence,
        )
    }

    private suspend fun fetchOrEmpty(symbol: String, interval: String): List<MarketEvent.CandleUpdate> = try {
        klineProvider.getKlines(
            symbol = symbol,
            interval = interval,
            limit = FETCH_LIMIT,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Fail CLOSED: an empty window resolves to insufficient-history, never a coerced side.
        logger.warn(e) { "Trend kline fetch failed for $symbol@$interval — resolving as insufficient history" }
        emptyList()
    }

    private fun latestPrice(context: DecisionContext): Double? = context.latestEvents
        .filterIsInstance<MarketEvent.PriceUpdate>()
        .filter { it.symbol == context.symbol }
        .maxByOrNull { it.timestamp }?.price

    companion object {
        const val INTERVAL_4H = "240"
        const val INTERVAL_1D = "D"

        /** Slope window + slack so the forming candle + fetch jitter never starve the window. */
        const val FETCH_LIMIT = TrendDirectionRule.SLOPE_WINDOW + 6

        const val RULE_4H = "TREND_4H_SLOPE"
        const val RULE_1D_AGREEMENT = "TREND_1D_AGREEMENT"

        const val EVIDENCE_SLOPE_4H = "slope4hPct"
        const val EVIDENCE_SLOPE_1D = "slope1dPct"
        const val EVIDENCE_SLOPE_FLOOR = "slopeFloorPct"
    }
}
