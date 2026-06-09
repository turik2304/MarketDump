plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.marketdump.ApplicationKt")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":santiment"))
    implementation(project(":bybit"))
    implementation(project(":storage"))
    implementation(project(":strategy"))
    implementation(project(":ai-common"))
    implementation(project(":ai-anthropic"))
    implementation(project(":ai-openai"))
    implementation(project(":ai-google"))
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlin.logging)
    implementation(libs.slf4j.api)
    implementation(libs.koin.core)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio) // CIO engine for the exitBacktest CLI's public kline HttpClient
    implementation(libs.logstash.logback.encoder)
    runtimeOnly(libs.logback.classic)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.3")
}

// C.P0 pre-check: run the lookahead-free ATR-vs-fixed exit backtest over recent Bybit history.
// Reads only PUBLIC market klines (no API keys, no orders) and reads MARKETDUMP_EXIT_* tuning from
// the environment, so multipliers can be re-tuned and re-run with zero trading risk before ENABLE.
//   ./gradlew :app:exitBacktest                      # default BTCUSDT, ETHUSDT
//   ./gradlew :app:exitBacktest --args="BTCUSDT"     # custom symbols
tasks.register<JavaExec>("exitBacktest") {
    group = "verification"
    description = "C.P0 pre-check: ATR-vs-fixed exit-rule backtest over recent Bybit klines (public data only)."
    mainClass.set("com.marketdump.app.backtest.ExitRuleBacktestRunnerKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// ADR-006 §4.6 EVAL-ONLY ATR parameter sweep: ranks a 600-candidate grid (incl. Wilder-RMA) against the
// incumbent over PUBLIC klines. No DB, no orders, no AppConfig change. Grid entries ⇒ mechanics-only.
//   ./gradlew :app:exitSweep                       # default BTCUSDT, ETHUSDT
//   ./gradlew :app:exitSweep --args="BTCUSDT"      # custom symbols
tasks.register<JavaExec>("exitSweep") {
    group = "verification"
    description = "ADR-006 §4.6 EVAL-ONLY ATR parameter sweep over recent Bybit klines (public data only, mechanics-only)."
    mainClass.set("com.marketdump.app.backtest.sweep.ExitRuleSweepMainKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// EVAL-ONLY breakeven-ratchet vs static-ATR exit comparison (paired, block-bootstrapped). No DB, no orders,
// no AppConfig change. Grid entries ⇒ mechanics-only (NOT §4.4 signal-conditioned eligible).
//   ./gradlew :app:exitRatchetBacktest
//   ./gradlew :app:exitRatchetBacktest --args="BTCUSDT --triggerR=1.0 --lockR=0.0"
tasks.register<JavaExec>("exitRatchetBacktest") {
    group = "verification"
    description = "EVAL-ONLY breakeven-ratchet vs static-ATR exit backtest over recent Bybit klines (public data only, mechanics-only)."
    mainClass.set("com.marketdump.app.backtest.ratchet.ExitRatchetBacktestMainKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// EVAL-ONLY offline decision-replay harness: replays historical TAKEN trades (from a LOCAL fixture exported
// read-only via scripts/export-decision-replay-fixture.sh) against a candidate entry-filter, scoring a paired
// baseline-vs-candidate result (subtractive Δnet-R + UTC-day block-bootstrap CI). PUBLIC klines only (for
// lookahead-safe CI/ER reconstruction); NO DB at compute, no orders, no AppConfig change. Never §4.4-eligible.
//   scripts/export-decision-replay-fixture.sh                                  # export the fixture first (read-only)
//   ./gradlew :app:decisionReplay --args='--filter=erchop --prediction="no discrimination expected"'
tasks.register<JavaExec>("decisionReplay") {
    group = "verification"
    description = "EVAL-ONLY offline decision-replay harness: paired baseline-vs-candidate entry-filter eval over a local fixture + public klines."
    mainClass.set("com.marketdump.app.backtest.decision.DecisionReplayMainKt")
    classpath = sourceSets["main"].runtimeClasspath
}
