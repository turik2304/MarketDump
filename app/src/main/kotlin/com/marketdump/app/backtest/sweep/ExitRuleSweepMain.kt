package com.marketdump.app.backtest.sweep

import com.marketdump.app.AppConfigLoader
import com.marketdump.app.backtest.ExitSweepRunner
import com.marketdump.bybit.market.bybitPublicKlineProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * CLI for `./gradlew :app:exitSweep` — ADR-006 §4.6 EVAL-ONLY ATR parameter sweep.
 *
 * In its own package (`…backtest.sweep`) because Kotlin scopes top-level `main` to the package, and the
 * existing `:app:exitBacktest` main already owns `com.marketdump.app.backtest`.
 *
 * PUBLIC klines only (no credentials, no DB, no orders, no AppConfig write) — paper-safe by
 * construction. Entries are GRID-only ⇒ mechanics-only (NOT ADR-006 §4.4 signal-conditioned eligible).
 * Prints the proposal table and writes it to `build/exit-sweep/260604-report.md`. Optional program
 * args override the symbol list (default BTCUSDT, ETHUSDT).
 *
 * Deliberately does NOT initialize `storageModule`/Koin: this tool must never touch a database
 * (especially never the prod DB), so signal-conditioned eval is intentionally out of scope here.
 */
fun main(args: Array<String>) = runBlocking {
    val config = AppConfigLoader.load()
    val symbols = if (args.isNotEmpty()) args.toList() else listOf("BTCUSDT", "ETHUSDT")

    val httpClient = HttpClient(CIO)
    try {
        val klineProvider = bybitPublicKlineProvider(httpClient, config.bybitMode)
        val report = ExitSweepRunner(config, klineProvider).run(symbols, System.currentTimeMillis())
        val rendered = report.render()
        println(rendered)
        runCatching {
            val dir = File("build/exit-sweep").apply { mkdirs() }
            File(dir, "260604-report.md").writeText(rendered) // spec §E artifact path
            println("\n(report written to build/exit-sweep/260604-report.md)")
        }
        Unit // main must return Unit for JavaExec's void main; runCatching above is Result<Unit>
    } finally {
        httpClient.close()
    }
}
