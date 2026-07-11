package com.marketdump.app.backtest.decision

import com.marketdump.app.AppConfigLoader
import com.marketdump.bybit.market.bybitPublicKlineProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * CLI for `./gradlew :app:decisionReplay` — EVAL-ONLY offline decision-replay harness.
 *
 * Replays historical TAKEN trades from a LOCAL fixture against a candidate entry-filter and prints a paired
 * baseline-vs-candidate report (subtractive Δnet-R + UTC-day block-bootstrap CI). Uses PUBLIC klines only
 * (for lookahead-safe CI/ER reconstruction); NO DB, no orders, no AppConfig write, no live effect (ADR-006
 * eval-only). In its own package because Kotlin scopes top-level `main` to the package.
 *
 * Required:
 *   --prediction="..."   pre-registered expectation (predict-before-measure; refuses to run without it)
 * Optional:
 *   --mode=<filter|horse-race|restraint|candidate-set>  default "filter" (subtractive entry-filter replay).
 *                        "horse-race" runs the null-baseline arms A(ai) vs B0(random) vs B1(4h-trend): each arm
 *                        takes its own direction at the SAME entry, simulated through the IDENTICAL ATR exit + cost
 *                        model, reported per-arm + paired ΔR(A−B0)/ΔR(A−B1). "restraint" (Increment 2) re-simulates
 *                        the REJECTED decisions (non_actions) the gate declined, through the same exit/cost model,
 *                        to measure ΔR(P_all−P_gate) = the value of the gate. "candidate-set" (Loop 36) scores the
 *                        FULL actionable committee space (candidate_points): it simulates BOTH LONG and SHORT once
 *                        per point and compares strategies (consensus-gate, always-trade, trend-only, per-provider,
 *                        random, no-action), reporting RESTRAINT (consensus−always-trade) + SELECTION
 *                        (consensus−trend) paired ΔnetR. Eval-only (skill-vs-luck/beta).
 *   --filter=<spec>      (filter mode) default "erchop"; also "minconf[:thr]", a generic "KEY:OP:THRESHOLD"
 *                        (e.g. "ci_1h:gt:61.8"; unknown feature keys are rejected), or a RAG-memory policy:
 *                        "ragmemory" (REPORT-ONLY retrieval + calibration metrics), "ragmemory-veto"
 *                        (conservative memory veto through the paired gate), or "ragmemory-discount[:k]" (soft
 *                        confidence-discount — deflate conf by k×overconfidence-gap then re-apply the live gate;
 *                        k∈{0.25,0.5,1.0}, default 0.5). Memory needs exit_time_ms +
 *                        outcome_created_at_ms in the fixture (re-export with the updated SQL) or it refuses.
 *                        Or "trend-align[:margin]" — VETO a COUNTER-trend trade (LONG when 4h slope<−margin,
 *                        SHORT when slope>+margin; B1 sign convention, fail-open on null); margin∈{0.0,0.05,0.1},
 *                        default 0.0. EVAL-ONLY; ≈ B1 beta, one-regime SIGN-not-proof (see report.md caveat).
 *   --seed=<long>        (horse-race) B0 random-direction seed; (horse-race/restraint) bootstrap seed; default 42.
 *   --horizon-hours=<n>  (horse-race/restraint) fixed forward sim window, default 48 (NOT A's recorded exit).
 *   --restraint-scope=<gate-only|all-directional>  (restraint) default "gate-only" (consensus + avg-confidence
 *                        rejections — the AI conviction gate). "all-directional" = every rejection (diagnostic).
 *   --fixture=<path>     default build/decision-replay/fixture.json (export via
 *                        scripts/export-decision-replay-fixture.sh — read-only, never at compute time here)
 *   --discount-conf-threshold=<n>  (ragmemory-discount) the min-avg-confidence the discount RE-APPLIES; default
 *                        0.58 = the PROD gate the trades were taken under (Loop 22), NOT the harness AppConfig
 *                        default 0.6. (Consensus threshold is read from config.minConsensusRatio = 0.667.)
 *   --candidate-consensus-threshold=<n> / --candidate-conf-threshold=<n>  (candidate-set) override the consensus
 *                        reconstruction thresholds; default to the live config (ratio 0.667, conf 0.6). A conf
 *                        ≠ the config default is a registered SENSITIVITY — the avg-conf gate migrated 0.58→0.6
 *                        mid-window, so re-running at 0.58 brackets the earlier era. Primary = config.
 *
 *   ./gradlew :app:decisionReplay --args='--filter=ragmemory --prediction="thin coverage at N=31"'
 *   ./gradlew :app:decisionReplay --args='--filter=ragmemory-discount:0.5 --prediction="beats veto: ΔnetR>=+0.93R, winners-sacrificed<4"'
 *   ./gradlew :app:decisionReplay --args='--filter=trend-align --prediction="beats do-nothing: ΔnetR>=+0.93R, winners-sacrificed<=3, LB>0"'
 *   ./gradlew :app:decisionReplay --args='--mode=horse-race --prediction="A≈B0, A<B1" --seed=42 --horizon-hours=48'
 *   ./gradlew :app:decisionReplay --args='--mode=restraint --restraint-scope=gate-only --prediction="gate netR>=0" --horizon-hours=48'
 *   ./gradlew :app:decisionReplay --args='--mode=candidate-set --prediction="consensus≈trend; restraint≈wash" --seed=42 --horizon-hours=48'
 */
fun main(args: Array<String>) = runBlocking {
    val prediction = argValue(args, "--prediction")
        ?: error("--prediction=\"...\" is REQUIRED (predict-before-measure). Re-run with your pre-registered expectation.")
    val mode = argValue(args, "--mode") ?: "filter"
    val filterSpec = argValue(args, "--filter") ?: "erchop"
    val seed = argValue(args, "--seed")?.toLongOrNull() ?: 42L
    val horizonHours = argValue(args, "--horizon-hours")?.toIntOrNull() ?: 48
    val restraintScope = argValue(args, "--restraint-scope") ?: "gate-only"
    val fixturePath = argValue(args, "--fixture") ?: "build/decision-replay/fixture.json"
    val discountConfThreshold = argValue(args, "--discount-conf-threshold")?.toDoubleOrNull() ?: 0.58
    // (candidate-set) consensus-gate reconstruction thresholds; default to the live AppConfig gate, resolved below.
    val candidateConsensusThreshold = argValue(args, "--candidate-consensus-threshold")?.toDoubleOrNull()
    val candidateConfThreshold = argValue(args, "--candidate-conf-threshold")?.toDoubleOrNull()

    val file = File(fixturePath)
    if (!file.exists()) {
        error("fixture not found at '$fixturePath' — export it first: scripts/export-decision-replay-fixture.sh")
    }
    val rawFixture = ReplayFixture.parse(file.readText())

    // COHORT GUARD (v2): every current replay mode measures the COMMITTEE cohort. Once the
    // trend flip lands, trend-sourced rows would silently contaminate committee-labelled
    // reports (horse-race per-provider stats, restraint scopes, candidate reconciliation) —
    // filter them here at the single load site and say so LOUDLY. Historical rows carry no
    // stamp (null = committee). Source-segmented modes arrive with the Gate A/B increment.
    val excludedTrendCases = rawFixture.cases.count { it.directionSource != null && it.directionSource != "COMMITTEE" }
    val excludedTrendNonActions = rawFixture.nonActions.count { it.directionSource != null && it.directionSource != "COMMITTEE" }
    // Persisted into report.md too (not stdout-only): the durable artifact must disclose the
    // reduced population (Codex round-4 P1).
    val cohortNote = if (excludedTrendCases + excludedTrendNonActions > 0) {
        "> COHORT FILTER: excluded $excludedTrendCases non-committee cases + $excludedTrendNonActions " +
            "non-committee non_actions of ${rawFixture.cases.size}/${rawFixture.nonActions.size} total " +
            "(current modes are committee-cohort only; NOT a full-population measure).\n\n"
    } else {
        ""
    }
    val fixture = if (cohortNote.isNotEmpty()) {
        rawFixture.copy(
            cases = rawFixture.cases.filter { it.directionSource == null || it.directionSource == "COMMITTEE" },
            nonActions = rawFixture.nonActions.filter { it.directionSource == null || it.directionSource == "COMMITTEE" },
        )
    } else {
        rawFixture
    }

    val config = AppConfigLoader.load()
    val httpClient = HttpClient(CIO)
    try {
        val klineProvider = bybitPublicKlineProvider(httpClient, config.bybitMode)
        val runner = DecisionReplayRunner(klineProvider)
        val renderedBody = when (mode) {
            "filter" -> if (FilterRegistry.isMemory(filterSpec)) {
                val memoryPolicy = FilterRegistry.parseMemory(filterSpec, discountConfThreshold, config.minConsensusRatio)
                if (memoryPolicy is RagMemoryDiscountPolicy) echoDiscountBar(memoryPolicy)
                runner.run(fixture, memoryPolicy, prediction).render()
            } else {
                val policy = FilterRegistry.parse(filterSpec)
                if (policy is TrendAlignFilter) echoTrendAlignBar(policy)
                runner.run(fixture, policy, prediction).render()
            }
            "horse-race" -> runner.runHorseRace(fixture, prediction, config, seed, horizonHours).render()
            "restraint" -> {
                val scope = RestraintScope.fromCli(restraintScope)
                    ?: error("unknown --restraint-scope '$restraintScope' (expected: gate-only | all-directional)")
                runner.runRestraint(fixture, prediction, config, seed, horizonHours, scope).render()
            }
            "candidate-set" -> {
                val ratioThr = candidateConsensusThreshold ?: config.minConsensusRatio
                val confThr = candidateConfThreshold ?: config.minAverageConfidence
                echoCandidateSetBar(ratioThr, confThr, config.minConsensusRatio, config.minAverageConfidence, seed, horizonHours)
                runner.runCandidateSet(fixture, prediction, config, seed, horizonHours, ratioThr, confThr).render()
            }
            else -> error("unknown --mode '$mode' (expected: filter | horse-race | restraint | candidate-set)")
        }
        val rendered = cohortNote + renderedBody
        println(rendered)
        runCatching {
            val dir = File("build/decision-replay").apply { mkdirs() }
            File(dir, "report.md").writeText(rendered)
            println("\n(report written to build/decision-replay/report.md)")
        }
        Unit // main must return Unit for JavaExec's void main; runCatching above is Result<Unit>
    } finally {
        httpClient.close()
    }
}

/** Reads `--key=value` (value may be quoted). Returns null if absent. */
private fun argValue(args: Array<String>, key: String): String? =
    args.firstOrNull { it.startsWith("$key=") }?.substringAfter("=")?.trim('"')

/**
 * Operator-facing stdout echo of the pre-registered bar + re-applied thresholds for a ragmemory-discount run
 * (predict-before-measure). Not persisted to report.md — the policy NAME carries k + thresholds + PRIMARY/SENSITIVITY
 * there; for k≠PRIMARY this loudly flags the run as sensitivity-only so it can't read as a headline pass/fail.
 */
private fun echoDiscountBar(p: RagMemoryDiscountPolicy) {
    val role = if (p.k == RagMemoryDiscountPolicy.PRIMARY_K) {
        "PRIMARY — the pre-registered headline k"
    } else {
        "SENSITIVITY ONLY — the primary bar applies to k=${RagMemoryDiscountPolicy.PRIMARY_K}"
    }
    println("== ragmemory-discount k=${p.k} [$role] ==")
    println(
        "   re-applied live gate: conf>=${p.confThreshold} (PROD gate the trades were taken under, Loop 22; " +
            "NOT the harness 0.6 default), consensus>=${p.consensusThreshold}",
    )
    println(
        "   pre-registered bar: BEATS ragmemory-veto iff ΔnetR>=+0.93R AND winners-sacrificed<4 AND a tighter " +
            "ΔmeanR 95% LB. Eval-only; promotion/liveEligible=false.",
    )
}

/**
 * Operator-facing stdout echo of the pre-registered bar + the one-regime/beta caveat for a trend-align run
 * (predict-before-measure). The persisted caveat lives in report.md (ReplayReport.renderTrendAlignCaveat); the
 * policy NAME carries the margin + PRIMARY/SENSITIVITY there, so for margin≠PRIMARY this run can't read as a
 * headline pass/fail.
 */
private fun echoTrendAlignBar(p: TrendAlignFilter) {
    val role = if (p.margin == TrendAlignFilter.PRIMARY_MARGIN) {
        "PRIMARY — the pre-registered headline margin"
    } else {
        "SENSITIVITY ONLY — the primary bar applies to margin=${TrendAlignFilter.PRIMARY_MARGIN}"
    }
    println("== trend-align margin=${p.margin} [$role] ==")
    println(
        "   rule: veto LONG if slope4h < -margin, veto SHORT if slope4h > +margin (B1 sign convention); " +
            "fail-open on null slope/direction.",
    )
    println(
        "   pre-registered bar: BEATS doing nothing iff ΔnetR>=+0.93R AND winners-sacrificed<=3 AND ΔmeanR 95% " +
            "LB>0. Eval-only; promotion/liveEligible=false.",
    )
    println(
        "   ⚠️ same beta as horse-race B1; one-regime in-sample fit is SIGN-not-proof — needs a generalization " +
            "check before any live shadow.",
    )
}

/**
 * Operator-facing stdout echo of the candidate-set reconstruction thresholds + the pre-registered framing
 * (predict-before-measure). The persisted caveats (degeneracy, threshold migration, ReversalGuard-out-of-scope,
 * one-regime) live in report.md (CandidateSetReport.render). A conf threshold ≠ the live config default is loudly
 * flagged as a registered SENSITIVITY so it can't read as the headline primary.
 */
private fun echoCandidateSetBar(
    ratioThreshold: Double,
    confThreshold: Double,
    configMinConsensusRatio: Double,
    configMinAvgConfidence: Double,
    seed: Long,
    horizonHours: Int,
) {
    // PRIMARY only when BOTH thresholds equal the live config — overriding EITHER is a registered sensitivity.
    val role = if (ratioThreshold == configMinConsensusRatio && confThreshold == configMinAvgConfidence) {
        "PRIMARY — the live AppConfig gate"
    } else {
        "SENSITIVITY ONLY — the primary bar uses config (ratio=$configMinConsensusRatio, conf=$configMinAvgConfidence)"
    }
    println("== candidate-set: consensus ratio>=$ratioThreshold, agreeing-conf>=$confThreshold [$role] ==")
    println("   seed=$seed, horizon=${horizonHours}h; BOTH LONG+SHORT simulated once per point; NoAction=0R.")
    println(
        "   pre-registered prior: CONSENSUS-GATE ≈ TREND-ONLY netR AND RESTRAINT ≈ wash ⇒ likely CONFIRMATORY " +
            "(committee redundant with trend-following). REAL finding = consensus netR materially > trend-only OR " +
            "restraint materially positive.",
    )
    println(
        "   ⚠️ avg-conf gate MIGRATED 0.58→0.6 mid-window ⇒ partition recovery is approximate; consensus-gate is " +
            "near-degenerate on this space (faithfulness anchor). Eval-only; promotion/liveEligible=false; " +
            "N≈322/one-regime = SIGN, not proof.",
    )
}
