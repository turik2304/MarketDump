package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection

/**
 * Provenance of a feature. ENTRY_ONLY is the only legal origin in this harness: every [FeatureKey] is
 * reconstructable from data available AT the decision instant, so a candidate filter can never key off
 * the realized outcome (oracle-safety). An OUTCOME origin deliberately does not exist.
 */
enum class FeatureOrigin { ENTRY_ONLY }

/**
 * The hardcoded allow-list of features a [ReplayPolicy] may read. Every key is [FeatureOrigin.ENTRY_ONLY]
 * by construction. The filter parser ([FilterRegistry]) rejects any key not in this enum — so a malformed
 * fixture cannot smuggle `pnl_percent` / `exit_reason` into the filterable feature space.
 *
 * FIDELITY SCOPE (eval-only): these are HARNESS-RECONSTRUCTED entry-time features for testing whether a
 * NEW candidate filter would discriminate — deterministic and lookahead-safe, but self-defined. Only the
 * CI/ER features are validated bit-for-bit against an external baseline (`scripts/erchop_precheck.py`). The
 * vote-derived and MarketStructure features are PROXIES — NOT guaranteed identical to the live
 * `ProviderVoteResolver` / `AnalysisContextBuilder` values; do not use them to replay an EXISTING live gate
 * without first reconciling against the live computation (or computing them in Kotlin via the real source).
 */
enum class FeatureKey(val origin: FeatureOrigin) {
    /** Consensus score on the decision (entry-time, straight from the fixture). */
    CONSENSUS_SCORE(FeatureOrigin.ENTRY_ONLY),
    /**
     * Mean confidence over providers whose directional signal matched the taken direction. A confidence
     * PROXY — NOT the live ProviderVoteResolver vote (which counts LONG/SHORT signals per provider and ties
     * to NEUTRAL); diverges only when a provider emits conflicting same-symbol signals.
     */
    AVG_CONFIDENCE(FeatureOrigin.ENTRY_ONLY),
    /** Count of providers whose directional signal matched the taken direction (same proxy caveat as AVG_CONFIDENCE). */
    AGREEING_PROVIDERS(FeatureOrigin.ENTRY_ONLY),
    /** Choppiness Index (period 14) on 1h, reconstructed lookahead-safe from public klines (parity-validated). */
    CI_1H(FeatureOrigin.ENTRY_ONLY),
    /** Kaufman Efficiency Ratio (period 10) on 1h (parity-validated vs erchop_precheck.py). */
    ER_1H(FeatureOrigin.ENTRY_ONLY),
    /** Choppiness Index (period 14) on 4h (parity-validated). */
    CI_4H(FeatureOrigin.ENTRY_ONLY),
    /** Kaufman Efficiency Ratio (period 10) on 4h (parity-validated). */
    ER_4H(FeatureOrigin.ENTRY_ONLY),
    /** Stdev of close-to-close returns (percent) over a fixed 14-candle 4h window (see FIDELITY SCOPE). */
    VOLATILITY_PCT_4H(FeatureOrigin.ENTRY_ONLY),
    /** Least-squares slope/candle as % of mean close, over a fixed 14-candle 4h window (NOT the live MarketStructure window). */
    TREND_SLOPE_PCT_4H(FeatureOrigin.ENTRY_ONLY),
    /** (maxHigh − minLow) / minLow as percent, over a fixed 14-candle 4h window (NOT the live MarketStructure window). */
    RANGE_PCT_4H(FeatureOrigin.ENTRY_ONLY),
    ;

    companion object {
        fun fromKey(key: String): FeatureKey? = entries.firstOrNull { it.name.equals(key, ignoreCase = true) }
    }
}

/**
 * Entry-time feature vector for one [ReplayCase]. A value is null when un-reconstructable (e.g. too few
 * klines, or no agreeing providers). Filters MUST fail-open on null (never veto on missing data).
 *
 * [takenDirection] is the case's recorded LONG/SHORT — entry-time CONTEXT, deliberately NOT a [FeatureKey]
 * (so it never enters the memory similarity space). [DecisionReplayRunner] always populates it from the parsed
 * case direction; it defaults to null so existing `ReplayFeatureSet(map)` unit constructions keep compiling.
 * A direction-aware policy (e.g. [TrendAlignFilter]) reads it; null/NEUTRAL means fail-open (keep).
 */
data class ReplayFeatureSet(
    val values: Map<FeatureKey, Double?>,
    val takenDirection: SignalDirection? = null,
) {
    operator fun get(key: FeatureKey): Double? = values[key]
}

/** Provider votes for one case, handed to the policy alongside the feature set (entry-time only). */
data class ProviderVotes(val rows: List<ProviderRow>)

/**
 * What a policy decides for a historical taken trade.
 * - [TakeRecorded]: keep the trade (its realized outcome stands).
 * - [Veto]: the candidate filter would have removed this trade (scored as 0R — opportunity cost).
 * - [DirectionChange]: the candidate would have flipped direction — UNSCOREABLE from a realized long/short
 *   outcome (a future public-kline counterfactual scorer is required), so it is excluded from paired stats.
 */
sealed interface ReplayAction {
    data object TakeRecorded : ReplayAction
    data class Veto(val reason: String) : ReplayAction
    data class DirectionChange(val direction: SignalDirection) : ReplayAction
}

/**
 * The seam. Entry filters implement this; a future RAG-shadow consumer implements the SAME interface
 * (it would emit [ReplayAction.DirectionChange]). The policy receives ONLY entry-time features + votes,
 * never the outcome.
 */
interface ReplayPolicy {
    val name: String
    fun decide(features: ReplayFeatureSet, votes: ProviderVotes): ReplayAction
}

/**
 * Memory-aware policy seam (RAG Increment 1): like [ReplayPolicy] but additionally handed the as-of
 * [MemoryLookup] — the candidate's OWN past same-direction outcomes on similar market structure, retrieved
 * under a strict dual no-lookahead cutoff (see [ExperienceMemoryIndex]). It still receives NO realized outcome
 * for the CURRENT trade (oracle-safe); the memory holds only PAST closed outcomes predating this entry. A
 * future RAG-shadow consumer implements this same seam.
 */
interface ReplayMemoryPolicy {
    val name: String

    /**
     * true ⇒ this policy NEVER vetoes (it exists only to surface retrieval/calibration metrics), so the report
     * SUPPRESSES the subtractive paired Δnet-R gate — a report-only run must not read as an economic gate.
     * false ⇒ the policy can veto and is scored through the same paired gate as the entry filters.
     */
    val reportOnly: Boolean

    fun decide(features: ReplayFeatureSet, votes: ProviderVotes, memory: MemoryLookup): ReplayAction
}

/** Numeric comparators for [ThresholdFilter]. */
enum class Comparator(val token: String, val symbol: String) {
    LT("lt", "<"), LE("le", "<="), GT("gt", ">"), GE("ge", ">=");

    fun test(value: Double, threshold: Double): Boolean = when (this) {
        LT -> value < threshold
        LE -> value <= threshold
        GT -> value > threshold
        GE -> value >= threshold
    }

    companion object {
        fun fromToken(t: String): Comparator? = entries.firstOrNull { it.token.equals(t, ignoreCase = true) }
    }
}

/**
 * Generic single-feature numeric predicate: VETO when `feature <cmp> threshold` holds. Fails OPEN when the
 * feature is null (missing data never vetoes). Only ENTRY_ONLY catalog keys are constructable.
 */
class ThresholdFilter(
    val key: FeatureKey,
    val cmp: Comparator,
    val threshold: Double,
) : ReplayPolicy {
    override val name: String = "${key.name.lowercase()}:${cmp.token}:$threshold"

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes): ReplayAction {
        val v = features[key] ?: return ReplayAction.TakeRecorded // fail-open on missing data
        return if (cmp.test(v, threshold)) ReplayAction.Veto("$name (value=$v)") else ReplayAction.TakeRecorded
    }

    companion object {
        /** Parse "KEY:OP:THRESHOLD" (e.g. "ci_1h:gt:61.8"). Throws on an unknown key/op or bad number. */
        fun parse(spec: String): ThresholdFilter {
            val parts = spec.split(":")
            require(parts.size == 3) { "filter spec must be KEY:OP:THRESHOLD, got '$spec'" }
            val key = FeatureKey.fromKey(parts[0])
                ?: throw IllegalArgumentException("unknown feature key '${parts[0]}'. Allowed: ${FeatureKey.entries.joinToString { it.name.lowercase() }}")
            val cmp = Comparator.fromToken(parts[1])
                ?: throw IllegalArgumentException("unknown comparator '${parts[1]}'. Allowed: ${Comparator.entries.joinToString { it.token }}")
            val threshold = parts[2].toDoubleOrNull()
                ?: throw IllegalArgumentException("threshold must be a number, got '${parts[2]}'")
            return ThresholdFilter(key, cmp, threshold)
        }
    }
}

/**
 * Reproduces the 2026-06-09 ER/Choppiness pre-check (`scripts/erchop_precheck.py`): VETO a trade whose
 * 1h entry context looked choppy — `CI_1H > 61.8` OR `ER_1H < 0.30` (each guarded so a null feature does
 * not contribute a veto). Built-in because the rule is compound (OR), which [ThresholdFilter] cannot
 * express. CI/ER are PASSIVE example features — the gate was rejected; this exists for the parity check,
 * not to be re-tuned on the same cohort.
 */
class ErChoppinessFilter(
    val ciThreshold: Double = 61.8,
    val erThreshold: Double = 0.30,
) : ReplayPolicy {
    override val name: String = "erchop(ci>$ciThreshold OR er<$erThreshold, 1h)"

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes): ReplayAction {
        val ci = features[FeatureKey.CI_1H]
        val er = features[FeatureKey.ER_1H]
        val choppyByCi = ci != null && ci > ciThreshold
        val inefficientByEr = er != null && er < erThreshold
        return if (choppyByCi || inefficientByEr) {
            ReplayAction.Veto("erchop: ci_1h=$ci er_1h=$er")
        } else {
            ReplayAction.TakeRecorded
        }
    }
}

/** VETO a trade whose agreeing-provider average confidence is below [threshold]. */
class MinAvgConfidenceFilter(val threshold: Double = 0.58) : ReplayPolicy {
    override val name: String = "minconf:$threshold"

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes): ReplayAction {
        val c = features[FeatureKey.AVG_CONFIDENCE] ?: return ReplayAction.TakeRecorded
        return if (c < threshold) ReplayAction.Veto("avg_confidence=$c < $threshold") else ReplayAction.TakeRecorded
    }
}

/**
 * VETO a taken trade whose direction is COUNTER to the lookahead-safe 4h trend ([FeatureKey.TREND_SLOPE_PCT_4H]):
 * a LONG while the 4h slope points down, or a SHORT while it points up. The sign convention is IDENTICAL to the
 * horse-race B1 arm ([HorseRaceArms.trendDirection]): slope>0 is LONG-aligned, slope<0 is SHORT-aligned.
 *
 * [margin] (>= 0) is a symmetric deadband: a trade is vetoed only when the trend opposes it by MORE than [margin],
 * so near-flat slopes (|slope| <= margin) and ALL with-trend trades are KEPT. margin=0 ⇒ veto any counter-trend.
 * Strict inequalities ⇒ an exact-flat slope (0) and the exact ±[margin] boundary are KEPT (a veto filter fails
 * safe on "no clear trend"; this intentionally differs from B1, which excludes a flat slope as unscoreable).
 * Fails OPEN (keep) when the slope OR the taken direction is missing, or the direction is NEUTRAL.
 *
 * EVAL-ONLY (Loop 34): captures largely the SAME beta as B1 (naive 4h-trend); a strong in-sample fit on ONE
 * regime is SIGN-not-proof. promotion/liveEligible stay false; advance only after a generalization check.
 */
class TrendAlignFilter(val margin: Double = PRIMARY_MARGIN) : ReplayPolicy {
    override val name: String = "trend-align(margin=$margin)" +
        if (margin == PRIMARY_MARGIN) " [PRIMARY]" else " [SENSITIVITY; primary margin=$PRIMARY_MARGIN]"

    override fun decide(features: ReplayFeatureSet, votes: ProviderVotes): ReplayAction {
        val slope = features[FeatureKey.TREND_SLOPE_PCT_4H] ?: return ReplayAction.TakeRecorded // fail-open: no trend
        val counterTrend = when (features.takenDirection) {
            SignalDirection.LONG -> slope < -margin
            SignalDirection.SHORT -> slope > margin
            else -> false // NEUTRAL or null direction → fail-open (keep)
        }
        return if (counterTrend) {
            ReplayAction.Veto("trend-align: dir=${features.takenDirection} slope4h=$slope counter-trend (margin=$margin)")
        } else {
            ReplayAction.TakeRecorded
        }
    }

    companion object {
        const val PRIMARY_MARGIN: Double = 0.0

        /** Pre-registered margins — an ad-hoc margin would be an unregistered tuning knob (mirrors discount-k). */
        val MARGIN_REGISTER: Set<Double> = setOf(0.0, 0.05, 0.1)
    }
}

/** Resolves a CLI `--filter=` spec to a [ReplayPolicy] (standard) or a [ReplayMemoryPolicy] (RAG memory). */
object FilterRegistry {
    fun parse(spec: String): ReplayPolicy {
        require(!isMemory(spec)) {
            "'$spec' is a memory policy — resolve it via parseMemory() (the ReplayMemoryPolicy run path), not parse()"
        }
        return when {
            spec == "erchop" -> ErChoppinessFilter()
            spec == "minconf" -> MinAvgConfidenceFilter()
            spec.startsWith("minconf:") -> MinAvgConfidenceFilter(
                spec.substringAfter(":").toDoubleOrNull()
                    ?: throw IllegalArgumentException("minconf threshold must be a number, got '${spec.substringAfter(":")}'"),
            )
            spec == "trend-align" -> TrendAlignFilter(TrendAlignFilter.PRIMARY_MARGIN)
            spec.startsWith("trend-align:") -> TrendAlignFilter(parseTrendAlignMargin(spec.substringAfter(":")))
            else -> ThresholdFilter.parse(spec)
        }
    }

    /** True for the memory-aware policies, which run through the [ReplayMemoryPolicy] path, not [parse]. */
    fun isMemory(spec: String): Boolean =
        spec == "ragmemory" || spec == "ragmemory-veto" ||
            spec == "ragmemory-discount" || spec.startsWith("ragmemory-discount:")

    /**
     * Resolve a memory-policy spec (caller checks [isMemory] first). [confThreshold]/[consensusThreshold] are the
     * live gate the discount RE-APPLIES — passed IN (not read from the harness AppConfig) so the discount uses the
     * PROD gate the trades were TAKEN under: conf 0.58 (Loop 22), NOT the harness AppConfig default 0.6; consensus
     * 0.667 (matches prod). Inert for `ragmemory`/`ragmemory-veto` (they don't re-apply the gate).
     */
    fun parseMemory(
        spec: String,
        confThreshold: Double = 0.58,
        consensusThreshold: Double = 0.667,
    ): ReplayMemoryPolicy = when {
        spec == "ragmemory" -> RagMemoryPolicy(veto = false)
        spec == "ragmemory-veto" -> RagMemoryPolicy(veto = true)
        spec == "ragmemory-discount" ->
            RagMemoryDiscountPolicy(RagMemoryDiscountPolicy.PRIMARY_K, confThreshold, consensusThreshold)
        spec.startsWith("ragmemory-discount:") ->
            RagMemoryDiscountPolicy(parseDiscountK(spec.substringAfter(":")), confThreshold, consensusThreshold)
        else -> throw IllegalArgumentException(
            "not a memory filter: '$spec' (expected ragmemory | ragmemory-veto | ragmemory-discount[:k])",
        )
    }

    /** Discount k must be a PRE-REGISTERED value — an ad-hoc k would be an unregistered tuning knob (Codex). */
    private fun parseDiscountK(raw: String): Double {
        val k = raw.toDoubleOrNull()
            ?: throw IllegalArgumentException("ragmemory-discount k must be a number, got '$raw'")
        require(k in RagMemoryDiscountPolicy.K_REGISTER) {
            "ragmemory-discount k must be one of ${RagMemoryDiscountPolicy.K_REGISTER.sorted()} (pre-registered), got $k"
        }
        return k
    }

    /** trend-align margin must be a finite, PRE-REGISTERED value — no ad-hoc tuning knob (mirrors [parseDiscountK]). */
    private fun parseTrendAlignMargin(raw: String): Double {
        val m = raw.toDoubleOrNull()
            ?: throw IllegalArgumentException("trend-align margin must be a number, got '$raw'")
        require(m.isFinite()) { "trend-align margin must be finite, got '$raw'" }
        require(m >= 0.0) { "trend-align margin must be >= 0, got '$raw'" }
        require(m in TrendAlignFilter.MARGIN_REGISTER) {
            "trend-align margin must be one of ${TrendAlignFilter.MARGIN_REGISTER.sorted()} (pre-registered), got $m"
        }
        return m
    }
}
