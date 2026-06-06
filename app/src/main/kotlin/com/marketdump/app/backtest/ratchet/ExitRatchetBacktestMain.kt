package com.marketdump.app.backtest.ratchet

import com.marketdump.app.AppConfigLoader
import com.marketdump.app.backtest.ExitRatchetBacktestRunner
import com.marketdump.bybit.market.bybitPublicKlineProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * CLI for `./gradlew :app:exitRatchetBacktest` — EVAL-ONLY breakeven-ratchet vs static-ATR exit backtest.
 *
 * Own package so the top-level `main` doesn't collide with the other backtest mains. PUBLIC klines only
 * (no credentials, no DB, no orders, no AppConfig write) — paper-safe by construction. Grid entries ⇒
 * mechanics-only (NOT ADR-006 §4.4 signal-conditioned eligible). Optional args: symbols… then
 * `--triggerR=X --lockR=Y` (defaults 1.0 / 0.0). Prints the report and writes build/exit-ratchet/report.md.
 *
 * Deliberately does NOT initialize storageModule/Koin: this tool must never touch a database.
 */
fun main(args: Array<String>) = runBlocking {
    val config = AppConfigLoader.load()
    val symbols = args.filterNot { it.startsWith("--") }.ifEmpty { listOf("BTCUSDT", "ETHUSDT") }
    val triggerRaw = args.firstOrNull { it.startsWith("--triggerR=") }?.substringAfter("=")
    val lockRaw = args.firstOrNull { it.startsWith("--lockR=") }?.substringAfter("=")
    // Distinguish "option absent" (use the default) from "option present but unparseable" — a typo like
    // --triggerR=abc must error, not silently fall back to the default and run with unintended parameters.
    if ((triggerRaw != null && triggerRaw.toDoubleOrNull() == null) || (lockRaw != null && lockRaw.toDoubleOrNull() == null)) {
        println("Invalid args: --triggerR / --lockR must be numbers (got triggerR=$triggerRaw, lockR=$lockRaw).")
        return@runBlocking
    }
    val triggerR = triggerRaw?.toDouble() ?: 1.0
    val lockR = lockRaw?.toDouble() ?: 0.0
    // Guard against fabricated favorable exits: lockR >= triggerR would place the stop above the price that
    // triggered the ratchet, so the next candle records an exit at a level never traded.
    if (!triggerR.isFinite() || triggerR <= 0.0 || !lockR.isFinite() || lockR < 0.0 || lockR >= triggerR) {
        println("Invalid args: require finite triggerR > 0 and 0 <= lockR < triggerR (got triggerR=$triggerR, lockR=$lockR).")
        return@runBlocking
    }

    val httpClient = HttpClient(CIO)
    try {
        val klineProvider = bybitPublicKlineProvider(httpClient, config.bybitMode)
        val report = ExitRatchetBacktestRunner(config, klineProvider).run(symbols, System.currentTimeMillis(), triggerR, lockR)
        val rendered = report.render()
        println(rendered)
        runCatching {
            val dir = File("build/exit-ratchet").apply { mkdirs() }
            File(dir, "report.md").writeText(rendered)
            println("\n(report written to build/exit-ratchet/report.md)")
        }
        Unit // main must return Unit for JavaExec's void main; runCatching above is Result<Unit>
    } finally {
        httpClient.close()
    }
}
