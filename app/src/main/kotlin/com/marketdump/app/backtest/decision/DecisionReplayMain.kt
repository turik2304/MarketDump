package com.marketdump.app.backtest.decision

import com.marketdump.app.AppConfigLoader
import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.bybit.market.bybitPublicKlineProvider
import com.marketdump.core.model.BybitMode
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
 *   ./gradlew :app:decisionReplay --args='--mode=trend-sweep --prediction="..." --profile=/path/prod.profile --cohort-from=<ms> --cohort-through=<ms>'  (primary floor grid is PINNED; --floors-sensitivity adds labeled arms)
 *   ./gradlew :app:decisionReplay --args='--mode=maker-fill --prediction="..." --profile=/path/prod.profile --cohort-from=<ms> --cohort-through=<ms> --trend-variant=FOUR_HOUR --trend-floor=0.05 --tick-sizes=BTCUSDT:0.1,ETHUSDT:0.01 --quote-timeout-seconds=180 --max-requotes=3 --max-chase-bps=25 --max-signal-age-seconds=900'
 *   ./gradlew :app:decisionReplay --args='--mode=trend-replication --prediction="loop38-b2: ..." --profile=/path/prod.profile --park-activated-at=<ms> --cohort-from=<ms> --cohort-through=<ms> --prior-cohort-from=1783765243000 --prior-cohort-through=1784974843000'  (Gate B2 TERMINAL one-shot; sealed allowlist — arm/floor/horizon/cutoff are registration constants; see docs/ops/loop/gate-b2-runbook.md)
 */
fun main(args: Array<String>) = runBlocking {
    val prediction = argValue(args, "--prediction")
        ?: error("--prediction=\"...\" is REQUIRED (predict-before-measure). Re-run with your pre-registered expectation.")
    val mode = argValue(args, "--mode") ?: "filter"
    // Gate B2's terminal CLI is SEALED: exact allowlist, no duplicates, no result-bearing knobs.
    if (mode == "trend-replication") validateReplicationArgs(args)
    val filterSpec = argValue(args, "--filter") ?: "erchop"
    val seed = argValue(args, "--seed")?.toLongOrNull() ?: 42L
    val horizonHours = argValue(args, "--horizon-hours")?.toIntOrNull() ?: 48
    val restraintScope = argValue(args, "--restraint-scope") ?: "gate-only"
    val fixturePath = argValue(args, "--fixture") ?: "build/decision-replay/fixture.json"
    val discountConfThreshold = argValue(args, "--discount-conf-threshold")?.toDoubleOrNull() ?: 0.58
    // (candidate-set) consensus-gate reconstruction thresholds; default to the live AppConfig gate, resolved below.
    val candidateConsensusThreshold = argValue(args, "--candidate-consensus-threshold")?.toDoubleOrNull()
    val candidateConfThreshold = argValue(args, "--candidate-conf-threshold")?.toDoubleOrNull()

    // v4 mode args (trend-sweep / maker-fill). The PRIMARY floor grid is PINNED in TrendSweepRunner
    // (Loop-37 registration) — there is deliberately NO --floors flag; CLI can only ADD sensitivity
    // arms, and a malformed entry ERRORS instead of being silently dropped (Codex review P0).
    val profilePath = argValue(args, "--profile")
    // Both cohort bounds are REQUIRED + strictly parsed for the v4 modes (a silent epoch-zero start
    // would score an unregistered historical population — Codex round-2 P0). Nullable here; the mode
    // branches enforce presence.
    val cohortFromMs = argValue(args, "--cohort-from")?.let {
        it.toLongOrNull() ?: error("--cohort-from is not a valid epoch-ms value: '$it'")
    }
    val cohortThroughMs = argValue(args, "--cohort-through")?.let {
        it.toLongOrNull() ?: error("--cohort-through is not a valid epoch-ms value: '$it'")
    }
    val cutoffMsArg = argValue(args, "--cutoff")?.toLongOrNull()
    val sensitivityFloors = (argValue(args, "--floors-sensitivity") ?: "").split(',')
        .map { it.trim() }.filter { it.isNotEmpty() }
        .map { it.toDoubleOrNull() ?: error("--floors-sensitivity contains a non-numeric entry: '$it'") }

    val file = File(fixturePath)
    if (!file.exists()) {
        error("fixture not found at '$fixturePath' — export it first: scripts/export-decision-replay-fixture.sh")
    }
    val fixtureText = file.readText()
    val rawFixture = ReplayFixture.parse(fixtureText)

    val legacyMode = mode in LEGACY_MODES

    // COHORT GUARD (legacy modes only): every LEGACY replay mode measures the COMMITTEE cohort. Once
    // the trend flip lands, trend-sourced rows would silently contaminate committee-labelled reports
    // (horse-race per-provider stats, restraint scopes, candidate reconciliation) — filter them in the
    // legacy dispatch and say so LOUDLY. Historical rows carry no stamp (null = committee). The v4
    // modes (trend-sweep / maker-fill) see the RAW fixture: they cohort by journal lane DELIBERATELY.
    val excludedTrendCases = rawFixture.cases.count { it.directionSource != null && it.directionSource != "COMMITTEE" }
    val excludedTrendNonActions = rawFixture.nonActions.count { it.directionSource != null && it.directionSource != "COMMITTEE" }
    // Persisted into report.md too (not stdout-only): the durable artifact must disclose the
    // reduced population (Codex round-4 P1).
    val cohortNote = if (legacyMode && excludedTrendCases + excludedTrendNonActions > 0) {
        "> COHORT FILTER: excluded $excludedTrendCases non-committee cases + $excludedTrendNonActions " +
            "non-committee non_actions of ${rawFixture.cases.size}/${rawFixture.nonActions.size} total " +
            "(legacy modes are committee-cohort only; NOT a full-population measure).\n\n"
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
        // The sim config the v4 modes actually scored under (profile-driven); legacy modes = loaded config.
        var simConfigUsed: com.marketdump.core.config.AppConfig = config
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
            "trend-sweep" -> {
                requireNotNull(profilePath) {
                    "--profile=<file> is REQUIRED for trend-sweep: the chronological simulation is meaningless " +
                        "under repo defaults (prod runs different cadence/whipsaw/risk values). Supply the " +
                        "deployment profile explicitly — it is echoed + hashed into the report."
                }
                requireNotNull(cohortFromMs) { "--cohort-from=<epoch-ms UTC> is REQUIRED (the registered cohort START — no silent epoch-zero population)" }
                requireNotNull(cohortThroughMs) { "--cohort-through=<epoch-ms UTC> is REQUIRED (pre-registered cohort cutoff)" }
                val dp = loadChronoProfile(profilePath, config)
                simConfigUsed = dp.simConfig
                val cutoff = cutoffMsArg ?: (cohortThroughMs + 2L * horizonHours * 3_600_000L)
                val exit = ExitRuleBacktestRunner(dp.simConfig, klineProvider)
                TrendSweepRunner(exit, dp.simConfig).run(
                    rawFixture,
                    TrendSweepRunner.Args(
                        prediction = prediction,
                        horizonHours = horizonHours,
                        cohortFromMs = cohortFromMs,
                        cohortThroughMs = cohortThroughMs,
                        cutoffMs = cutoff,
                        sensitivityFloors = sensitivityFloors,
                        profile = dp.chrono,
                        profileEcho = dp.echo,
                    ),
                )
            }
            "maker-fill" -> {
                requireNotNull(profilePath) { "--profile=<file> is REQUIRED for maker-fill (chronological primary)" }
                requireNotNull(cohortFromMs) { "--cohort-from=<epoch-ms UTC> is REQUIRED (the registered cohort START — no silent epoch-zero population)" }
                requireNotNull(cohortThroughMs) { "--cohort-through=<epoch-ms UTC> is REQUIRED (pre-registered cohort cutoff)" }
                val dp = loadChronoProfile(profilePath, config)
                simConfigUsed = dp.simConfig
                val cutoff = cutoffMsArg ?: (cohortThroughMs + 2L * horizonHours * 3_600_000L)
                val variant = com.marketdump.core.model.TrendVariant.valueOf(
                    (argValue(args, "--trend-variant") ?: error("--trend-variant is REQUIRED (the frozen Gate-B arm)")).uppercase(),
                )
                val floor = argValue(args, "--trend-floor")?.toDoubleOrNull()
                    ?: error("--trend-floor is REQUIRED (the frozen Gate-B floor)")
                val tickSizes = (argValue(args, "--tick-sizes") ?: error("--tick-sizes=SYMBOL:v,... is REQUIRED"))
                    .split(',').associate { spec ->
                        val (sym, v) = spec.trim().split(':', limit = 2)
                        sym to java.math.BigDecimal(v)
                    }
                // Every maker policy parameter is EXPLICITLY pre-registered — no hidden defaults, and an
                // unparseable value ERRORS instead of silently falling back (Codex review P0).
                fun requiredArg(name: String): String =
                    argValue(args, name) ?: error("$name is REQUIRED (pre-registered maker parameter — no hidden defaults)")
                fun requiredLong(name: String): Long =
                    requiredArg(name).toLongOrNull() ?: error("$name is not a valid integer: '${argValue(args, name)}'")
                val exit = ExitRuleBacktestRunner(dp.simConfig, klineProvider)
                MakerFillReplayRunner(exit, dp.simConfig).run(
                    rawFixture,
                    MakerFillReplayRunner.Args(
                        prediction = prediction,
                        horizonHours = horizonHours,
                        cohortFromMs = cohortFromMs,
                        cohortThroughMs = cohortThroughMs,
                        cutoffMs = cutoff,
                        trendVariant = variant,
                        trendFloor = floor,
                        tickSizes = tickSizes,
                        quoteTimeoutSeconds = requiredLong("--quote-timeout-seconds"),
                        maxRequotes = requiredLong("--max-requotes").let {
                            // Domain-validate BEFORE narrowing: Long.toInt() overflow or a negative
                            // would silently corrupt the chase loop (Codex round-3 P1).
                            require(it in 0..MAX_REQUOTES_CEILING) { "--max-requotes must be in 0..$MAX_REQUOTES_CEILING, got $it" }
                            it.toInt()
                        },
                        maxChaseBps = (requiredArg("--max-chase-bps").toDoubleOrNull()
                            ?: error("--max-chase-bps is not a valid number")).also {
                            // NaN makes every chase comparison false — the guard would silently vanish.
                            require(it.isFinite() && it > 0.0) { "--max-chase-bps must be a finite positive number, got $it" }
                        },
                        maxSignalAgeSeconds = requiredLong("--max-signal-age-seconds"),
                        profile = dp.chrono,
                        profileEcho = dp.echo,
                    ),
                )
            }
            "trend-replication" -> {
                requireNotNull(profilePath) { "--profile=<file> is REQUIRED for trend-replication (chronological primary)" }
                requireNotNull(cohortFromMs) { "--cohort-from=<epoch-ms UTC> is REQUIRED (must equal the FIRST selected fresh row — provenance echo, not selection)" }
                requireNotNull(cohortThroughMs) { "--cohort-through=<epoch-ms UTC> is REQUIRED (must equal the LAST selected fresh row — provenance echo, not selection)" }
                val parkActivatedAt = argValue(args, "--park-activated-at")?.toLongOrNull()
                    ?: error("--park-activated-at=<epoch-ms UTC> is REQUIRED (the VERIFIED cap-0 boot instant — the registered fresh-cohort anchor)")
                val priorFrom = argValue(args, "--prior-cohort-from")?.toLongOrNull()
                    ?: error("--prior-cohort-from=<epoch-ms UTC> is REQUIRED (the registered July constant — provenance echo)")
                val priorThrough = argValue(args, "--prior-cohort-through")?.toLongOrNull()
                    ?: error("--prior-cohort-through=<epoch-ms UTC> is REQUIRED (the registered July constant — provenance echo)")
                // DEMO pin: the repo invariant holds even for the keyless public provider — the terminal
                // gate refuses to run against a production-mode process config, and the provider is
                // constructed EXPLICITLY with DEMO rather than inheriting whatever the process resolved.
                require(config.bybitMode == BybitMode.DEMO) {
                    "trend-replication requires bybitMode=DEMO (repo invariant: paper-only) — refusing under ${config.bybitMode}"
                }
                val dp = loadChronoProfile(profilePath, config)
                simConfigUsed = dp.simConfig
                val exit = ExitRuleBacktestRunner(dp.simConfig, bybitPublicKlineProvider(httpClient, BybitMode.DEMO))
                TrendReplicationRunner(exit, dp.simConfig).run(
                    rawFixture,
                    TrendReplicationRunner.Args(
                        prediction = prediction,
                        parkActivatedAtMs = parkActivatedAt,
                        cohortFromMs = cohortFromMs,
                        cohortThroughMs = cohortThroughMs,
                        priorCohortFromMs = priorFrom,
                        priorCohortThroughMs = priorThrough,
                        profile = dp.chrono,
                        profileEcho = dp.echo,
                    ),
                )
            }
            else -> error("unknown --mode '$mode' (expected: filter | horse-race | restraint | candidate-set | trend-sweep | maker-fill | trend-replication)")
        }
        // Cost provenance (persisted, every mode): legacy filter/memory modes score RECORDED outcomes —
        // the replay cost model does NOT apply there and must not be presented as effective. maker-fill
        // trades are costed under the explicit PER-LEG maker override, NOT the config taker fees.
        val costNote = when (mode) {
            "filter" -> ReplayCostProvenance.notApplied()
            "maker-fill" -> ReplayCostProvenance.fromPerLeg(
                ExitRuleBacktestRunner.PerLegFriction(
                    entryFeeBps = MakerFillReplayRunner.MAKER_FEE_BPS,
                    tpFeeBps = MakerFillReplayRunner.MAKER_FEE_BPS,
                    slFeeBps = MakerFillReplayRunner.TAKER_FEE_BPS,
                    entrySlippageBps = 0.0,
                    tpSlippageBps = 0.0,
                    slSlippageBps = simConfigUsed.exitBacktestSlippageBps,
                ),
            ) + " (maker cohort; the TP-taker sensitivity row is costed separately; the taker baseline uses the profile sim config)"
            else -> ReplayCostProvenance.fromConfig(simConfigUsed)
        }
        if (mode == "trend-replication") {
            // TERMINAL artifact discipline (Loop 38, Gate B2): FULL-identity provenance (64-char
            // hashes, complete git SHA + tracked-dirty flag, mode echo); a write failure fails the
            // run NONZERO (no runCatching); an existing primary artifact is never overwritten —
            // one result-bearing run, enforced at the artifact layer too.
            val provenance = buildString {
                appendLine(
                    "> **Run provenance (TERMINAL):** fixture sha256=${sha256Full(fixtureText)} " +
                        "(schema v${rawFixture.schemaVersion}, generated ${rawFixture.generatedAtUtc.ifEmpty { "?" }}); " +
                        "git=${gitRevisionFull()}; bybitMode=${config.bybitMode} tradingMode=${config.tradingMode}; " +
                        "args=`${args.joinToString(" ")}`",
                )
                appendLine(">")
                appendLine("> $costNote")
                appendLine()
            }
            val rendered = provenance + renderedBody
            println(rendered)
            val dir = File("build/decision-replay").apply { mkdirs() }
            val artifact = File(dir, "report-trend-replication-$cohortThroughMs.md")
            require(!artifact.exists()) {
                "terminal artifact ${artifact.path} already exists — refusing to overwrite (ONE result-bearing " +
                    "run; a legitimately new registration must archive the existing report first)"
            }
            artifact.writeText(rendered)
            println("\n(terminal report written to ${artifact.path}; report sha256=${sha256Full(rendered)})")
        } else {
            val provenance = buildString {
                appendLine("> **Run provenance:** fixture sha256=${sha256(fixtureText)} (schema v${rawFixture.schemaVersion}, " +
                    "generated ${rawFixture.generatedAtUtc.ifEmpty { "?" }}); git=${gitRevision()}; args=`${args.joinToString(" ")}`")
                appendLine(">")
                appendLine("> $costNote")
                appendLine()
            }
            val rendered = provenance + cohortNote + renderedBody
            println(rendered)
            runCatching {
                val dir = File("build/decision-replay").apply { mkdirs() }
                // Mode/cohort-specific artifact first (reports were previously overwritten across runs —
                // Codex plan review), then the legacy report.md for existing tooling/compat.
                val suffix = cohortThroughMs?.let { "-$it" } ?: ""
                val perMode = File(dir, "report-$mode$suffix.md")
                perMode.writeText(rendered)
                File(dir, "report.md").writeText(rendered)
                println("\n(report written to ${perMode.path} and build/decision-replay/report.md)")
            }
        }
        Unit // main must return Unit for JavaExec's void main; runCatching above is Result<Unit>
    } finally {
        httpClient.close()
    }
}

private val LEGACY_MODES = setOf("filter", "horse-race", "restraint", "candidate-set")

/** Sanity ceiling for --max-requotes (domain guard before Long→Int narrowing). */
private const val MAX_REQUOTES_CEILING = 1000L

/** SHA-256 hex of [text] — the fixture identity in every report's provenance block. */
private fun sha256(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)

/** Best-effort git revision for provenance (a report artifact without code identity is unattributable). */
private fun gitRevision(): String = runCatching {
    val p = ProcessBuilder("git", "rev-parse", "--short", "HEAD").redirectErrorStream(true).start()
    p.inputStream.bufferedReader().readText().trim().ifEmpty { "unknown" }.also { p.waitFor() }
}.getOrDefault("unknown")

/** FULL 64-hex SHA-256 — terminal (Gate B2) provenance is complete identity, never truncated. */
private fun sha256Full(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * FULL git identity for terminal runs: complete SHA + tracked-tree dirty flag. LOUD failure — a
 * terminal artifact with "unknown" code identity would be unattributable evidence (Codex plan review).
 */
private fun gitRevisionFull(): String {
    fun exec(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        require(p.waitFor() == 0) { "terminal provenance requires git identity: '${cmd.joinToString(" ")}' failed: $out" }
        return out
    }
    val sha = exec("git", "rev-parse", "HEAD")
    val dirty = exec("git", "status", "--porcelain", "--untracked-files=no").isNotEmpty()
    return if (dirty) "$sha (TRACKED-DIRTY)" else sha
}

/** trend-replication accepts EXACTLY these keys — everything result-bearing is a registration constant. */
internal val REPLICATION_ALLOWED_ARGS = setOf(
    "--mode", "--prediction", "--profile", "--fixture",
    "--park-activated-at", "--cohort-from", "--cohort-through",
    "--prior-cohort-from", "--prior-cohort-through",
)

/**
 * Gate B2's sealed CLI: reject duplicates (the first-match-wins parser would silently ignore the
 * second value), unknown keys, and every result-bearing knob — `--horizon-hours`, `--cutoff`,
 * `--trend-variant`, `--trend-floor`, `--floors-sensitivity`, `--seed` are REGISTRATION CONSTANTS
 * in [TrendReplicationRunner], deliberately not arguments.
 */
internal fun validateReplicationArgs(args: Array<String>) {
    val keys = args.map { it.substringBefore('=') }
    val dups = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    require(dups.isEmpty()) {
        "trend-replication: duplicate argument(s) $dups — the terminal CLI accepts each key exactly once"
    }
    val unknown = keys.filterNot { it in REPLICATION_ALLOWED_ARGS }
    require(unknown.isEmpty()) {
        "trend-replication: forbidden/unknown argument(s) $unknown — the terminal run accepts ONLY " +
            "${REPLICATION_ALLOWED_ARGS.sorted()} (arm/floor/horizon/cutoff/seed are registration constants, not knobs)"
    }
}

/** The parsed deployment profile: chrono gates + the SIM config (ATR/exit/fee geometry) + report echo. */
private data class DeploymentProfile(
    val chrono: ChronologicalReplaySimulator.ChronoProfile,
    val simConfig: com.marketdump.core.config.AppConfig,
    val echo: String,
)

/**
 * Parse the deployment-profile file (KEY=VALUE; EVERY decision-affecting field REQUIRED — a missing
 * key fails loudly rather than silently inheriting a repo/env default). The profile drives BOTH the
 * chronological gate chain AND the exit-simulation geometry ([DeploymentProfile.simConfig] — ATR
 * interval/period/multiplier/RR, stop clamps, path interval, fee/slippage): hashing one deployment
 * while scoring another was the Codex round-1 P0.
 */
private fun loadChronoProfile(path: String, base: com.marketdump.core.config.AppConfig): DeploymentProfile {
    val f = File(path)
    require(f.exists()) { "profile file not found: $path" }
    val text = f.readText()
    val props = java.util.Properties().apply { load(text.reader()) }
    fun req(key: String): String = props.getProperty(key)
        ?: error("profile missing REQUIRED key '$key' (implicit repo defaults are refused for primary runs)")
    val chrono = ChronologicalReplaySimulator.ChronoProfile(
        cycleMinutes = req("cycleMinutes").toInt(),
        cooldownMinutes = req("cooldownMinutes").toInt(),
        antiWhipsawEnabled = req("antiWhipsawEnabled").toBooleanStrict(),
        antiWhipsawStopCountThreshold = req("antiWhipsawStopCountThreshold").toInt(),
        antiWhipsawLookbackCycles = req("antiWhipsawLookbackCycles").toInt(),
        antiWhipsawCooldownCycles = req("antiWhipsawCooldownCycles").toInt(),
        maxDailyLossPercent = req("maxDailyLossPercent").toDouble(),
        maxWeeklyLossPercent = req("maxWeeklyLossPercent").toDouble(),
        maxRiskPerTradePercent = req("maxRiskPerTradePercent").toDouble(),
        reversalShadowMode = req("reversalShadowMode").toBooleanStrict(),
    )
    val simConfig = base.copy(
        analysisCycleIntervalMinutes = chrono.cycleMinutes.toLong(),
        cooldownMinutes = chrono.cooldownMinutes.toLong(),
        maxDailyLossPercent = chrono.maxDailyLossPercent,
        maxWeeklyLossPercent = chrono.maxWeeklyLossPercent,
        maxRiskPerTradePercent = chrono.maxRiskPerTradePercent,
        exitAtrEnabled = true,
        exitAtrInterval = req("exitAtrInterval"),
        exitAtrPeriod = req("exitAtrPeriod").toInt(),
        exitAtrStopMultiplier = req("exitAtrStopMultiplier").toDouble(),
        exitRewardRiskRatio = req("exitRewardRiskRatio").toDouble(),
        exitMinStopPercent = req("exitMinStopPercent").toDouble(),
        exitMaxStopPercent = req("exitMaxStopPercent").toDouble(),
        exitBacktestPathInterval = req("exitBacktestPathInterval"),
        exitBacktestFeeBps = req("exitBacktestFeeBps").toDouble(),
        exitBacktestSlippageBps = req("exitBacktestSlippageBps").toDouble(),
        // Split-fee knobs are CLEARED: netPnlPercent gives them precedence over the single fee, so a
        // non-null value inherited from the PROCESS ENVIRONMENT would silently out-vote the profile
        // (Codex round-2 P0). The profile's single fee governs; maker per-leg costs are explicit.
        exitBacktestEntryFeeBps = null,
        exitBacktestTpFeeBps = null,
        exitBacktestSlFeeBps = null,
    )
    val echo = "**Deployment profile** (`$path`, sha256=${sha256(text)}): $chrono | " +
        "sim: atr=${simConfig.exitAtrInterval}/${simConfig.exitAtrPeriod}×${simConfig.exitAtrStopMultiplier} " +
        "rr=${simConfig.exitRewardRiskRatio} clamps=[${simConfig.exitMinStopPercent},${simConfig.exitMaxStopPercent}] " +
        "path=${simConfig.exitBacktestPathInterval} fee=${simConfig.exitBacktestFeeBps}bps slip=${simConfig.exitBacktestSlippageBps}bps"
    return DeploymentProfile(chrono, simConfig, echo)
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
