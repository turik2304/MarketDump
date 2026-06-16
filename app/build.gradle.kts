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

// EVAL-ONLY offline decision-replay harness over a LOCAL fixture exported read-only via
// scripts/export-decision-replay-fixture.sh. Two modes (PUBLIC klines only; NO DB at compute, no orders, no
// AppConfig change; never §4.4-eligible):
//   --mode=filter (default): replay TAKEN trades vs a candidate entry-filter (subtractive Δnet-R + UTC-day
//                            block-bootstrap CI).
//   --mode=horse-race:       null-baseline arms A(ai) vs B0(random) vs B1(4h-trend) — each takes its own
//                            direction at the SAME entry, simulated through the IDENTICAL ATR exit + cost model,
//                            reported per-arm + paired ΔR(A−B0)/ΔR(A−B1). Answers skill-vs-luck/beta.
//   --mode=restraint:        re-simulate the REJECTED decisions (non_actions) the gate declined through the same
//                            exit/cost model — measures ΔR(P_all−P_gate), the value of the gate (Increment 2).
//                            --restraint-scope=gate-only (default) | all-directional. Re-export the fixture first.
//   --mode=candidate-set:    score the FULL actionable committee space (candidate_points) — simulate BOTH LONG and
//                            SHORT once per point and compare strategies (consensus-gate, always-trade, trend-only,
//                            per-provider, random, no-action); reports RESTRAINT + SELECTION paired ΔnetR (Loop 36).
//   scripts/export-decision-replay-fixture.sh                                  # export the fixture first (read-only)
//   ./gradlew :app:decisionReplay --args='--filter=erchop --prediction="no discrimination expected"'
//   ./gradlew :app:decisionReplay --args='--mode=horse-race --prediction="A≈B0, A<B1" --seed=42 --horizon-hours=48'
//   ./gradlew :app:decisionReplay --args='--mode=restraint --restraint-scope=gate-only --prediction="gate netR>=0"'
//   ./gradlew :app:decisionReplay --args='--mode=candidate-set --prediction="consensus≈trend; restraint≈wash" --horizon-hours=48'
tasks.register<JavaExec>("decisionReplay") {
    group = "verification"
    description = "EVAL-ONLY offline decision-replay: --mode=filter (paired entry-filter eval), --mode=horse-race (A/B0/B1 null-baseline arms), --mode=restraint (value-of-gate over rejected non_actions), or --mode=candidate-set (full-space strategy comparison) over a local fixture + public klines."
    mainClass.set("com.marketdump.app.backtest.decision.DecisionReplayMainKt")
    classpath = sourceSets["main"].runtimeClasspath
}
