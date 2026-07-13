package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.MakerEntryPolicy
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.SignalDirection
import com.marketdump.core.model.TrendVariant
import com.marketdump.strategy.TrendDirectionRule
import java.math.BigDecimal

/**
 * `--mode=maker-fill` (Gate A tooling, `OHLC_1M_CAUSAL_PROXY / PRELIMINARY_ONLY`): simulates the
 * maker-first entry policy over public 1m candles for the FROZEN Gate-B arm and reports whether
 * passive entry survives adverse selection. The PRIMARY numbers come from the SAME
 * [ChronologicalReplaySimulator] as Gate B (fills and abandons mutate occupancy/cooldown/whipsaw
 * state); the per-point conditional table is a labeled DIAGNOSTIC. The taker comparison is the same
 * chronological run with the market entry model. The Flip-1 real-BBO shadow trace remains the
 * DECISIVE maker gate — this study is a causally-safe upper bound, and says so in its own header.
 *
 * Pinned OHLC adapter (approved plan; every rule is causal):
 *  - BBO proxy from the PREVIOUS fully-closed 1m candle close C: bid ≈ tickFloor(C) − spread·tick,
 *    ask ≈ tickCeil(C) + spread·tick (pre-registered 1-tick synthetic spread; 0-tick sensitivity);
 *  - the candle immediately PRECEDING the first fully-post-signal candle seeds the first quote, so
 *    the first post-signal candle is a genuine fill opportunity (not a wasted seed);
 *  - a quote derived from candle N is ACTIVE FROM candle N+1 — candle N's range can never fill it;
 *  - fills by penetration: touch `low ≤ q` / 1-tick `low ≤ q−t` / 2-tick `low ≤ q−2t` (SHORT on high);
 *  - a fill is KNOWABLE at its candle's close; exits simulate from the NEXT candle;
 *  - quotes and the chase guard anchor to the RECORDED journal `signal_price` (never the market-fill
 *    open — the never-worse cap and chase distance need the price the live decision actually saw);
 *  - timeout/re-quote transitions come from the SHARED [MakerEntryPolicy.onUnfilledInterval] — the
 *    same pure policy Increment 2's live state machine must use;
 *  - the synchronous chase mirrors the LIVE nonterminal-attempt interlock: the symbol is OCCUPIED for
 *    the whole chase window. [Args] therefore REQUIRES maxSignalAge ≤ the cycle interval, so no later
 *    signal can arrive while a chase is unresolved (the causal-overlap hazard cannot occur).
 */
internal class MakerFillReplayRunner(
    private val exit: ExitRuleBacktestRunner,
    private val config: AppConfig,
) {

    data class Args(
        val prediction: String,
        val horizonHours: Int,
        val cohortFromMs: Long,
        val cohortThroughMs: Long,
        val cutoffMs: Long,
        val trendVariant: TrendVariant,
        val trendFloor: Double,
        val tickSizes: Map<String, BigDecimal>,
        val quoteTimeoutSeconds: Long,
        val maxRequotes: Int,
        val maxChaseBps: Double,
        val maxSignalAgeSeconds: Long,
        val profile: ChronologicalReplaySimulator.ChronoProfile,
        val profileEcho: String,
    ) {
        init {
            require(quoteTimeoutSeconds > 0 && quoteTimeoutSeconds % 60L == 0L) {
                "--quote-timeout-seconds must be a positive 60s multiple (1m candles cannot model sub-minute transitions)"
            }
            require(maxSignalAgeSeconds > 0 && maxSignalAgeSeconds % 60L == 0L) {
                "--max-signal-age-seconds must be a positive 60s multiple"
            }
            require(quoteTimeoutSeconds <= maxSignalAgeSeconds) {
                "--quote-timeout-seconds ($quoteTimeoutSeconds) must not exceed --max-signal-age-seconds " +
                    "($maxSignalAgeSeconds): a quote cannot outlive the age cap (also bounds the Int narrowing)."
            }
            require(maxSignalAgeSeconds <= profile.cycleMinutes * 60L) {
                "--max-signal-age-seconds (${maxSignalAgeSeconds}s) must not exceed the cycle interval " +
                    "(${profile.cycleMinutes * 60}s): the chase occupies the symbol (live nonterminal-attempt " +
                    "interlock) and must resolve before the next signal can exist."
            }
        }
    }

    /** The maker friction profile (v2 spec §4): maker entry/TP 2.0bps no slippage; SL taker 5.5bps + slip. */
    private fun makerFriction(tpTakerSensitivity: Boolean) = ExitRuleBacktestRunner.PerLegFriction(
        entryFeeBps = MAKER_FEE_BPS,
        tpFeeBps = if (tpTakerSensitivity) TAKER_FEE_BPS else MAKER_FEE_BPS,
        slFeeBps = TAKER_FEE_BPS,
        entrySlippageBps = 0.0,
        tpSlippageBps = if (tpTakerSensitivity) config.exitBacktestSlippageBps else 0.0,
        slSlippageBps = config.exitBacktestSlippageBps,
    )

    suspend fun run(fixture: ReplayFixture, args: Args): String {
        require(fixture.schemaVersion >= 4) { "--mode=maker-fill requires a schema v4 fixture" }
        val dark = fixture.directionEvaluations
            .filter { it.dark && it.directionSource == "TREND" && it.evaluatedAtMs in args.cohortFromMs..args.cohortThroughMs }
            .sortedBy { it.evaluatedAtMs }
        require(dark.isNotEmpty()) { "no dark TREND rows in the cohort window" }
        // Fail-closed primary validation (same discipline as trend-sweep): duplicate journal keys
        // would corrupt occupancy and paired accounting (Codex review P0).
        val dupKeys = dark.groupBy { "${it.cycleId}:${it.symbol}" }.filterValues { it.size > 1 }.keys
        require(dupKeys.isEmpty()) {
            "PRIMARY RUN INVALID: duplicate dark keys ${dupKeys.take(5)} (${dupKeys.size} total) — fail closed."
        }
        // Timing-stamp validation, identical to trend-sweep (Codex round-2 P0): a null feature_as_of
        // is never rewritten to the signal time, and a post-signal cutoff is lookahead — fail closed.
        val badTiming = dark.filter { it.featureAsOfMs == null || it.featureAsOfMs > it.evaluatedAtMs }
        require(badTiming.isEmpty()) {
            "PRIMARY RUN INVALID: ${badTiming.size} dark row(s) with null or post-signal feature_as_of " +
                "(${badTiming.take(3).map { "${it.cycleId}:${it.symbol}" }}) — journal corruption, fail closed."
        }
        // Chase-window interlock (Codex round-3): tighter-than-max-age same-symbol spacing (restart
        // rows) is NOT a reason to reject the registered cohort — those rows are chronologically
        // SUPPRESSED by the entry model (`chase_window_interlock`, a 0R pick), exactly as the live
        // nonterminal-attempt interlock would block them. See [MakerOhlcEntryModel.attempt].

        val symbols = dark.map { it.symbol }.distinct().sorted()
        for (s in symbols) {
            require(args.tickSizes.containsKey(s)) {
                "--tick-sizes missing '$s' (explicit CLI tick sizes are REQUIRED — today's instrument spec " +
                    "is not historically constant, and InstrumentRegistry is internal to :bybit)"
            }
        }

        // Frozen-arm directions via the ONE shared rule (same recompute as trend-sweep).
        val forward = ReplayForwardSimulator(exit, config, args.horizonHours, args.cutoffMs)
        val c4h = HashMap<String, List<MarketEvent.CandleUpdate>>()
        val c1d = HashMap<String, List<MarketEvent.CandleUpdate>>()
        val minute = HashMap<String, List<MarketEvent.CandleUpdate>>()
        for (s in symbols) {
            val rows = dark.filter { it.symbol == s }
            val minAsOf = rows.minOf { it.featureAsOfMs!! } // validated non-null + <= evaluatedAt above
            val maxAsOf = rows.maxOf { it.featureAsOfMs!! }
            val lb = (TrendDirectionRule.SLOPE_WINDOW + 6).toLong()
            c4h[s] = exit.fetchRange(s, "240", minAsOf - lb * TrendDirectionRule.FOUR_HOUR_INTERVAL_MS, maxAsOf)
            c1d[s] = if (args.trendVariant == TrendVariant.FOUR_HOUR_DAILY_AGREEMENT) {
                exit.fetchRange(s, "D", minAsOf - lb * TrendDirectionRule.DAILY_INTERVAL_MS, maxAsOf)
            } else {
                emptyList()
            }
            forward.prepareSymbol(s, rows.minOf { it.evaluatedAtMs }, rows.maxOf { it.evaluatedAtMs })
            val maxAge = args.maxSignalAgeSeconds * 1000L
            // One extra minute BEFORE the earliest signal: the preceding candle seeds the first quote.
            minute[s] = forward.fetchMinuteCandles(
                s,
                rows.minOf { it.evaluatedAtMs } - 2 * MS_PER_MINUTE,
                rows.maxOf { it.evaluatedAtMs } + maxAge + MS_PER_MINUTE,
            )
        }

        // The recorded signal prices — the quote cap + chase origin. A row without a usable anchor is
        // excluded + counted, never silently substituted with the market open. Usable = positive price
        // AND a verified observation timestamp AT/BEFORE the signal (an unverified or post-signal
        // observation could anchor the maker replay to future data — Codex round-3 P0).
        val signalPriceByKey = HashMap<String, Double>()
        var noSignalPrice = 0
        var invalidSignalPriceTiming = 0
        val usableDark = dark.filter { e ->
            val sp = e.signalPrice
            val at = e.signalPriceObservedAtMs
            when {
                sp == null || sp <= 0.0 -> {
                    noSignalPrice++
                    false
                }
                at == null || at > e.evaluatedAtMs -> {
                    invalidSignalPriceTiming++
                    false
                }
                else -> {
                    signalPriceByKey["${e.cycleId}:${e.symbol}"] = sp
                    true
                }
            }
        }

        val points = usableDark.map { forward.preparePoint("${it.cycleId}:${it.symbol}", it.symbol, it.evaluatedAtMs) }
        val scoreable = points.filter { it.scoreable }
        val skipCounts = points.filter { !it.scoreable }.groupingBy { it.skippedReason ?: "?" }.eachCount()
        // Maturity is decided on the FULL registered window population BEFORE any exclusion — an
        // immature row dropped for a bad price anchor must still make the run provisional (Codex
        // round-4 P0). The bound is the ACTUAL fetched data frontier, not the declared cutoff (the
        // default cutoff of cohortThrough + 2×horizon made a cutoff-based check vacuously mature —
        // Codex round-5 P0).
        val provisional = skipCounts.containsKey(ReplayForwardSimulator.SkipReason.IMMATURE_HORIZON) ||
            dark.any { e ->
                val frontier = forward.dataFrontierMs(e.symbol)
                frontier == null || e.evaluatedAtMs + args.horizonHours * 3_600_000L > frontier
            }
        val armDir: Map<String, SignalDirection?> = usableDark.associate { e ->
            val eval = TrendDirectionRule.evaluate(
                candles4h = c4h.getValue(e.symbol),
                candles1d = c1d.getValue(e.symbol),
                asOfMs = e.featureAsOfMs!!, // validated non-null + <= evaluatedAt above
                variant = args.trendVariant,
                minAbsSlopePct = args.trendFloor,
            )
            "${e.cycleId}:${e.symbol}" to eval.direction
        }

        val chrono = ChronologicalReplaySimulator(args.profile)
        val takerBaseline = chrono.run("taker_market", scoreable, { armDir[it.pointKey] }, MarketChronoEntry)

        val report = StringBuilder()
        report.appendLine("# Gate A — maker-fill (OHLC_1M_CAUSAL_PROXY / PRELIMINARY_ONLY)")
        report.appendLine()
        report.appendLine("**Prediction (pre-registered):** ${args.prediction}")
        report.appendLine()
        report.appendLine(args.profileEcho)
        report.appendLine()
        report.appendLine(
            "> **PRELIMINARY_ONLY:** historical BBO/queue position is unobservable — this study models fills " +
                "from 1m OHLC penetration against a synthetic-spread proxy. The Flip-1 real-BBO shadow-maker " +
                "trace is the DECISIVE maker gate.",
        )
        report.appendLine()
        report.appendLine("Arm: variant=${args.trendVariant} floor=${args.trendFloor} | quoteTimeout=${args.quoteTimeoutSeconds}s " +
            "maxRequotes=${args.maxRequotes} maxChase=${args.maxChaseBps}bps maxAge=${args.maxSignalAgeSeconds}s | " +
            "ticks=${args.tickSizes}")
        report.appendLine(
            "Population: ${dark.size} dark rows, $noSignalPrice without signal_price + " +
                "$invalidSignalPriceTiming with missing/post-signal observation timestamps (excluded), " +
                "${scoreable.size} scoreable, skipped=$skipCounts",
        )
        val extraFps = symbols.joinToString(" ") { s ->
            "$s[${ReplayForwardSimulator.fingerprintOf("1m", minute.getValue(s))} " +
                "${ReplayForwardSimulator.fingerprintOf("4h", c4h.getValue(s))} " +
                "${ReplayForwardSimulator.fingerprintOf("1d", c1d.getValue(s))}]"
        }
        report.appendLine("Kline windows: ${forward.klineFingerprint()} | maker/trend: $extraFps")
        report.appendLine()
        report.appendLine("| model | fills | fillRate% | tFill p50/p90 (min) | policy netR | PF | maxDD(R) | W-fill% | L-fill% | gap(L−W)pp | abandonedW | dodgedL | ΔnetR vs taker |")
        report.appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|")

        data class TwoTick(
            val res: ChronologicalReplaySimulator.ChronoArmResult,
            val gapPp: Double,
            val pairedVsTaker: Double,
        )
        var twoTick: TwoTick? = null
        var tpTakerPositive: Boolean? = null
        // MODEL-INDEPENDENT data-completeness gate (Codex round-10 P0s): per-model or per-outcome
        // screening yields OUTCOME-SELECTED populations (0-tick fills before a gap that 2-tick
        // reaches unfilled — the hard-to-fill rows vanish from exactly the models they hurt), and
        // pointwise screening cannot know which rows chronology would even attempt. The registered
        // resolution is the strict one Codex offered: every DIRECTIONAL row must have a COMPLETE
        // minute window (seed + contiguous 1m coverage through the age deadline) INDEPENDENT of any
        // model/outcome — otherwise the PRIMARY RUN IS INVALID (fail closed). All models and ONE
        // taker baseline then share the identical population; classify()'s data-loss branches
        // become defensive (visible as "data_loss:*" suppressions if ever reached).
        run {
            val incomplete = ArrayList<String>()
            for (p in scoreable) {
                if (armDir[p.pointKey] == null) continue // never attempted by any model
                val candles = minute[p.symbol].orEmpty()
                val firstPostIdx = candles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= p.signalTimeMs }
                val deadline = p.signalTimeMs + args.maxSignalAgeSeconds * 1000L
                val ok = firstPostIdx > 0 && run {
                    var prevStart = candles[firstPostIdx - 1].timestamp.toEpochMilliseconds()
                    var covered = false
                    for (j in firstPostIdx until candles.size) {
                        val startJ = candles[j].timestamp.toEpochMilliseconds()
                        if (startJ != prevStart + MS_PER_MINUTE) break
                        prevStart = startJ
                        if (startJ + MS_PER_MINUTE > deadline) {
                            covered = true
                            break
                        }
                    }
                    covered
                }
                if (!ok) incomplete += p.pointKey
            }
            require(incomplete.isEmpty()) {
                "PRIMARY RUN INVALID: ${incomplete.size} directional row(s) lack a complete minute window " +
                    "(seed + contiguous 1m coverage through the age deadline): ${incomplete.take(5)} — " +
                    "missing market data cannot be scored as policy behavior OR silently excluded per model " +
                    "(outcome-selected populations); fail closed."
            }
        }
        for (pen in listOf(0, 1, 2)) {
            val entry = MakerOhlcEntryModel(forward, minute, signalPriceByKey, args, pen, SPREAD_TICKS_PRIMARY, makerFriction(false))
            val res = chrono.run("maker_${pen}tick", scoreable, { armDir[it.pointKey] }, entry)
            val stats = fillStats(res, entry, scoreable, armDir)
            val paired = ReplayMetrics.strategyPairedDelta("maker_${pen}tick", "taker_market", res.picks, takerBaseline.picks)
            report.appendLine(
                "| ${pen}-tick | ${res.trades.size} | ${stats.fillRatePct.fmt()} | ${stats.p50Min}/${stats.p90Min} | " +
                    "${res.netR.fmt()} | ${res.pfExecuted.fmt()} | ${res.maxDrawdownR.fmt()} | ${stats.winnerFillPct.fmt()} | " +
                    "${stats.loserFillPct.fmt()} | ${stats.gapPp.fmt()} | ${stats.abandonedWinners} | ${stats.dodgedLosers} | " +
                    "${paired.totalDeltaNetR.fmt()} |",
            )
            if (pen == 2) {
                twoTick = TwoTick(res, stats.gapPp, paired.totalDeltaNetR)
                // TP-taker sensitivity on the primary penetration model (identical population).
                val sens = chrono.run(
                    "maker_2tick_tp_taker", scoreable, { armDir[it.pointKey] },
                    MakerOhlcEntryModel(forward, minute, signalPriceByKey, args, pen, SPREAD_TICKS_PRIMARY, makerFriction(true)),
                )
                tpTakerPositive = sens.netR > 0.0
                report.appendLine("| 2-tick TP-taker sens | ${sens.trades.size} | - | - | ${sens.netR.fmt()} | ${sens.pfExecuted.fmt()} | ${sens.maxDrawdownR.fmt()} | - | - | - | - | - | - |")
                // Zero-spread sensitivity on the SAME population (the completeness gate is
                // model-independent, so no per-model screening exists to diverge).
                val zeroSpread = chrono.run(
                    "maker_2tick_0spread", scoreable, { armDir[it.pointKey] },
                    MakerOhlcEntryModel(forward, minute, signalPriceByKey, args, pen, 0, makerFriction(false)),
                )
                report.appendLine("| 2-tick 0-spread sens | ${zeroSpread.trades.size} | - | - | ${zeroSpread.netR.fmt()} | ${zeroSpread.pfExecuted.fmt()} | ${zeroSpread.maxDrawdownR.fmt()} | - | - | - | - | - | - |")
            }
        }
        report.appendLine("| taker baseline | ${takerBaseline.trades.size} | 100.0 | - | ${takerBaseline.netR.fmt()} | ${takerBaseline.pfExecuted.fmt()} | ${takerBaseline.maxDrawdownR.fmt()} | - | - | - | - | - | 0 |")
        report.appendLine()
        report.appendLine("> Fill-bias labels are NON-CIRCULAR: winner/loser classified from the arm's independent " +
            "taker outcome at the raw signal, never from maker-filled economics. Policy netR scores abandons as 0R " +
            "(conditional-only economics are selection-biased). Fee model: maker ${MAKER_FEE_BPS}bps entry/TP + 0 slip, " +
            "SL ${TAKER_FEE_BPS}bps + taker slip.")
        report.appendLine()
        val t = twoTick
        val status = when {
            provisional -> "GATE_A_PROVISIONAL (immature cohort — NOT result-bearing)"
            t == null -> "GATE_A_INCOMPLETE"
            REGISTERED_FILL_GAP_THRESHOLD_PP == null || REGISTERED_DD_REGRESSION_LIMIT_R == null ->
                "GATE_A_METRICS_ONLY — the fill-gap and DD-regression bars are NOT yet ledger-registered. " +
                    "They are CODE CONSTANTS (REGISTERED_* in MakerFillReplayRunner), null in this build: the " +
                    "registration commit must set them TOGETHER with the ledger entry — no CLI value can " +
                    "substitute for registration."
            t.res.trades.size < MIN_FILLS -> "GATE_A_FAIL_PRELIMINARY (<$MIN_FILLS fills at 2-tick — not pass-eligible)"
            t.res.netR > 0.0 && t.res.pfExecuted.isFinite() && t.res.pfExecuted >= MIN_PF &&
                t.pairedVsTaker >= 0.0 &&
                t.gapPp <= REGISTERED_FILL_GAP_THRESHOLD_PP &&
                t.res.maxDrawdownR <= takerBaseline.maxDrawdownR + REGISTERED_DD_REGRESSION_LIMIT_R &&
                (tpTakerPositive == true) ->
                "GATE_A_PASS_PRELIMINARY (2-tick; decisive gate = Flip-1 shadow trace)"
            else -> "GATE_A_FAIL_PRELIMINARY (2-tick model)"
        }
        report.appendLine("## STATUS: $status")
        return report.toString()
    }

    private data class FillStats(
        val fillRatePct: Double,
        val p50Min: Long,
        val p90Min: Long,
        val winnerFillPct: Double,
        val loserFillPct: Double,
        val gapPp: Double,
        val abandonedWinners: Int,
        val dodgedLosers: Int,
    )

    private fun fillStats(
        res: ChronologicalReplaySimulator.ChronoArmResult,
        entry: MakerOhlcEntryModel,
        points: List<ReplayForwardSimulator.PreparedPoint>,
        armDir: Map<String, SignalDirection?>,
    ): FillStats {
        val attempted = entry.attempted
        val filledKeys = res.trades.map { it.pointKey }.toSet()
        val tFills = entry.fillDelaysMs.sorted()
        fun pct(p: Double): Long = if (tFills.isEmpty()) 0L else tFills[((tFills.size - 1) * p).toInt()] / 60_000L
        // Non-circular W/L labels: the arm's own INDEPENDENT taker outcome at the raw signal.
        var winners = 0; var winnersFilled = 0; var losers = 0; var losersFilled = 0
        var abandonedWinners = 0; var dodgedLosers = 0
        for (p in points) {
            val dir = armDir[p.pointKey] ?: continue
            if (p.pointKey !in attempted) continue
            val taker = p.simFor(dir)?.horizonRealized ?: continue
            val isWinner = taker.netPnlPct > 0.0
            val filled = p.pointKey in filledKeys
            if (isWinner) { winners++; if (filled) winnersFilled++ else abandonedWinners++ }
            else { losers++; if (filled) losersFilled++ else dodgedLosers++ }
        }
        val wPct = if (winners > 0) winnersFilled.toDouble() / winners * 100.0 else 0.0
        val lPct = if (losers > 0) losersFilled.toDouble() / losers * 100.0 else 0.0
        return FillStats(
            fillRatePct = if (attempted.isNotEmpty()) filledKeys.size.toDouble() / attempted.size * 100.0 else 0.0,
            p50Min = pct(0.50),
            p90Min = pct(0.90),
            winnerFillPct = wPct,
            loserFillPct = lPct,
            gapPp = lPct - wPct,
            abandonedWinners = abandonedWinners,
            dodgedLosers = dodgedLosers,
        )
    }

    private fun Double.fmt(): String = "%.3f".format(this)

    companion object {
        const val MAKER_FEE_BPS = 2.0
        const val TAKER_FEE_BPS = 5.5
        const val MIN_FILLS = 20
        const val MIN_PF = 1.3

        /** Pre-registered synthetic spread (ticks each side of the proxy close); 0 = the sensitivity case. */
        const val SPREAD_TICKS_PRIMARY = 1

        /**
         * The Gate-A pass bars — LEDGER-REGISTERED CODE CONSTANTS (ledger §"Gate-A threshold
         * REGISTRATION", 2026-07-13; operator-approved PRE-RESULT — no result-bearing maker run has
         * been executed; CLI arguments can never substitute — Codex round-2 P0).
         *
         * Fill gap ≤ 10.0pp (loserFillPct − winnerFillPct): maker all-in saving ≈ 0.11R/trade at the
         * ~1% stop scale vs adverse-selection drag ≈ 0.6·gap R/attempt at the live 40%-win/RR-1.6
         * profile ⇒ breakeven ≈ 18pp; registered at ~half breakeven. At the 20-fill floor the gap
         * SE ≈ 20pp — a MECHANISM GUARD, not an estimator; the decisive maker gate stays the Flip-1
         * real-BBO shadow trace.
         *
         * DD regression ≤ 1.5R (maker maxDrawdownR vs taker baseline; positive-magnitude dd =
         * peak − cum): abandons reshuffle the path by ±1–2R at cohort scale; systematic
         * loser-concentration shows larger; 1.5R ≈ 25% of the live-observed ~5.9R max DD.
         */
        val REGISTERED_FILL_GAP_THRESHOLD_PP: Double? = 10.0
        val REGISTERED_DD_REGRESSION_LIMIT_R: Double? = 1.5
        private const val MS_PER_MINUTE = 60_000L
    }
}

/**
 * The pinned OHLC 1m fill adapter (see [MakerFillReplayRunner] doc): quotes via [MakerEntryPolicy]
 * against the synthetic-spread proxy, fills by [penetrationTicks], transitions via the SHARED
 * [MakerEntryPolicy.onUnfilledInterval]. Anchors the quote cap and chase guard to the RECORDED
 * journal signal price.
 *
 * [classify] is the PURE walk (no state mutation) with INCREMENTAL data-loss detection (Codex
 * round-9): the preceding seed candle is REQUIRED (a first-post-signal seed silently delays every
 * quote a minute — missing seed = data loss); contiguity is checked candle-by-candle DURING the
 * walk, so a gap or truncation matters only when it occurs BEFORE the attempt's own terminal event
 * (a fill in minute two does not care about a hole in minute ten). [AttemptClassification.DataLoss]
 * rows are excluded from the SHARED maker/taker population BEFORE chronology — data loss is never a
 * policy pick.
 */
internal class MakerOhlcEntryModel(
    private val forward: ReplayForwardSimulator,
    private val minuteCandles: Map<String, List<MarketEvent.CandleUpdate>>,
    private val signalPriceByKey: Map<String, Double>,
    private val args: MakerFillReplayRunner.Args,
    private val penetrationTicks: Int,
    private val spreadTicks: Int,
    private val friction: ExitRuleBacktestRunner.PerLegFriction,
) : ChronoEntryModel {

    sealed class AttemptClassification {
        data class Filled(val sim: ReplayForwardSimulator.DirectionalSim, val fillKnownAtMs: Long) : AttemptClassification()
        data class PolicyAbandon(val reason: String, val terminalMs: Long) : AttemptClassification()
        data class DataLoss(val reason: String) : AttemptClassification()
    }

    val attempted = LinkedHashSet<String>()
    val fillDelaysMs = ArrayList<Long>()

    /** When the prior same-symbol chase ACTUALLY terminated (fill-known / abandon instant). */
    private val chaseEndBySymbol = HashMap<String, Long>()

    override fun attempt(
        point: ReplayForwardSimulator.PreparedPoint,
        direction: SignalDirection,
    ): ChronoEntryResult {
        // Chase-window interlock: block ONLY while the prior same-symbol chase is genuinely still
        // unresolved at this signal's instant (its recorded TERMINATION time is after this signal) —
        // an attempt that timed out after one minute must not shadow a restart row ten minutes later
        // (Codex round-4 P0). Live analog: the nonterminal-attempt interlock clears on terminal state.
        val priorEnd = chaseEndBySymbol[point.symbol]
        if (priorEnd != null && point.signalTimeMs < priorEnd) {
            return ChronoEntryResult.Abandoned("chase_window_interlock")
        }
        return when (val c = classify(point, direction)) {
            is AttemptClassification.Filled -> {
                attempted += point.pointKey
                fillDelaysMs += c.fillKnownAtMs - point.signalTimeMs
                chaseEndBySymbol[point.symbol] = c.fillKnownAtMs
                ChronoEntryResult.Filled(c.sim, c.fillKnownAtMs)
            }
            is AttemptClassification.PolicyAbandon -> {
                attempted += point.pointKey
                chaseEndBySymbol[point.symbol] = c.terminalMs
                ChronoEntryResult.Abandoned(c.reason)
            }
            // DEFENSIVE ONLY: data-loss rows are screened out of the population before chronology —
            // reaching this branch means the runner's screening was bypassed.
            is AttemptClassification.DataLoss -> ChronoEntryResult.Abandoned("data_loss:${c.reason}")
        }
    }

    /** The PURE walk — safe as a dry population screen before any chronology (no state mutation). */
    fun classify(
        point: ReplayForwardSimulator.PreparedPoint,
        direction: SignalDirection,
    ): AttemptClassification {
        val signalPrice = signalPriceByKey[point.pointKey]
            ?: return AttemptClassification.DataLoss("no_signal_price")
        val tick = args.tickSizes[point.symbol]
            ?: return AttemptClassification.DataLoss("no_tick_size")
        val candles = minuteCandles[point.symbol]
            ?: return AttemptClassification.DataLoss("no_minute_candles")
        // Window: the candle immediately PRECEDING the first fully-post-signal candle seeds the first
        // quote (its close is known by the signal instant); fills start from the first post-signal
        // candle — index 1 of this window (a quote from candle N is active only from N+1). A MISSING
        // seed would silently delay every quote by one minute — data loss, never a degraded policy
        // (Codex round-9 P0).
        val firstPostIdx = candles.indexOfFirst { it.timestamp.toEpochMilliseconds() >= point.signalTimeMs }
        if (firstPostIdx < 0) return AttemptClassification.DataLoss("no_minute_window")
        if (firstPostIdx == 0) return AttemptClassification.DataLoss("missing_seed_candle")
        val window = candles.subList(firstPostIdx - 1, candles.size)
        if (window.size < 2) return AttemptClassification.DataLoss("minute_window_truncated")

        val timeoutCandles = (args.quoteTimeoutSeconds / 60L).toInt()
        val tickD = tick.toDouble()
        var requotes = 0
        var quote: Double? = null
        var quoteAgeCandles = 0

        var prevClose = window[0].close
        var prevStartMs = window[0].timestamp.toEpochMilliseconds()
        var i = 1
        while (i < window.size) {
            val c = window[i]
            val candleStartMs = c.timestamp.toEpochMilliseconds()
            // INCREMENTAL continuity (Codex round-9 P0): a hole matters only while the attempt is
            // still live — a fill/abandon in minute two never cares about a gap in minute ten; a gap
            // the walk actually REACHES is data loss, never a once-ticked quote age.
            if (candleStartMs != prevStartMs + MS_PER_MINUTE) {
                return AttemptClassification.DataLoss("minute_window_gap")
            }
            val nowMs = candleStartMs + MS_PER_MINUTE // decisions at candle CLOSE
            // Terminal-time honesty (Codex rounds 5-7): both abandon conditions are decidable at
            // this candle's START; compute both candidates, EARLIEST wins. The age deadline is a
            // pure clock instant (strict `>` ⇒ expiry at deadline + 1ms), never candle-delayed.
            val chaseTerminalMs = if (MakerEntryPolicy.chaseExceeded(direction, signalPrice, prevClose, args.maxChaseBps)) {
                candleStartMs
            } else {
                null
            }
            val ageTerminalMs = if (MakerEntryPolicy.signalAgeExceeded(nowMs, point.signalTimeMs, args.maxSignalAgeSeconds)) {
                point.signalTimeMs + args.maxSignalAgeSeconds * 1000L + 1
            } else {
                null
            }
            if (chaseTerminalMs != null && (ageTerminalMs == null || chaseTerminalMs <= ageTerminalMs)) {
                return AttemptClassification.PolicyAbandon("chase_exceeded", chaseTerminalMs)
            }
            if (ageTerminalMs != null) {
                return AttemptClassification.PolicyAbandon("signal_age", ageTerminalMs)
            }
            if (quote == null) {
                // (Re)quote from the PREVIOUS fully-closed candle's synthetic BBO, capped at the SIGNAL.
                val bidProxy = MakerEntryPolicy.tickFloor(prevClose, tick).toDouble() - spreadTicks * tickD
                val askProxy = MakerEntryPolicy.tickCeil(prevClose, tick).toDouble() + spreadTicks * tickD
                quote = MakerEntryPolicy.quote(direction, signalPrice, bidProxy, askProxy, tick).toDouble()
                quoteAgeCandles = 0
            }
            val q = quote
            val filled = if (direction == SignalDirection.LONG) {
                c.low <= q - penetrationTicks * tickD
            } else {
                c.high >= q + penetrationTicks * tickD
            }
            if (filled) {
                val fillKnownAtMs = nowMs
                val sim = forward.timedOutcome(
                    symbol = point.symbol,
                    direction = direction,
                    entryPrice = q,
                    entryAtMs = fillKnownAtMs, // exits begin at/after the fill-known instant (next candle)
                    planAsOfMs = point.signalTimeMs,
                    friction = friction,
                ) ?: return AttemptClassification.DataLoss("no_atr_at_fill")
                return AttemptClassification.Filled(sim, fillKnownAtMs)
            }
            quoteAgeCandles++
            when (MakerEntryPolicy.onUnfilledInterval(quoteAgeCandles, timeoutCandles, requotes, args.maxRequotes)) {
                MakerEntryPolicy.ChaseAction.KEEP_QUOTE -> Unit
                MakerEntryPolicy.ChaseAction.REQUOTE -> {
                    requotes++
                    quote = null // re-quote next iteration from the latest closed candle
                }
                MakerEntryPolicy.ChaseAction.ABANDON -> return AttemptClassification.PolicyAbandon("requotes_exhausted", nowMs)
            }
            prevClose = c.close
            prevStartMs = candleStartMs
            i++
        }
        // The window ran out BEFORE any policy terminal — truncated data, not an abandonment.
        return AttemptClassification.DataLoss("minute_window_truncated")
    }

    private companion object {
        const val MS_PER_MINUTE = 60_000L
    }
}
