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
 *   --filter=<spec>      default "erchop"; also "minconf[:thr]", a generic "KEY:OP:THRESHOLD"
 *                        (e.g. "ci_1h:gt:61.8"; unknown feature keys are rejected), or a RAG-memory policy:
 *                        "ragmemory" (REPORT-ONLY retrieval + calibration metrics) or "ragmemory-veto"
 *                        (conservative memory veto through the paired gate). Memory needs exit_time_ms +
 *                        outcome_created_at_ms in the fixture (re-export with the updated SQL) or it refuses.
 *   --fixture=<path>     default build/decision-replay/fixture.json (export via
 *                        scripts/export-decision-replay-fixture.sh — read-only, never at compute time here)
 *
 *   ./gradlew :app:decisionReplay --args='--filter=ragmemory --prediction="thin coverage at N=31"'
 */
fun main(args: Array<String>) = runBlocking {
    val prediction = argValue(args, "--prediction")
        ?: error("--prediction=\"...\" is REQUIRED (predict-before-measure). Re-run with your pre-registered expectation.")
    val filterSpec = argValue(args, "--filter") ?: "erchop"
    val fixturePath = argValue(args, "--fixture") ?: "build/decision-replay/fixture.json"

    val file = File(fixturePath)
    if (!file.exists()) {
        error("fixture not found at '$fixturePath' — export it first: scripts/export-decision-replay-fixture.sh")
    }
    val fixture = ReplayFixture.parse(file.readText())

    val config = AppConfigLoader.load()
    val httpClient = HttpClient(CIO)
    try {
        val klineProvider = bybitPublicKlineProvider(httpClient, config.bybitMode)
        val runner = DecisionReplayRunner(klineProvider)
        val report = if (FilterRegistry.isMemory(filterSpec)) {
            runner.run(fixture, FilterRegistry.parseMemory(filterSpec), prediction)
        } else {
            runner.run(fixture, FilterRegistry.parse(filterSpec), prediction)
        }
        val rendered = report.render()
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
