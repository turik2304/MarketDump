plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.json)
    implementation(libs.exposed.kotlin.datetime)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.koin.core)
    implementation(libs.kotlin.logging)
    implementation(libs.slf4j.api)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    // Schema-upgrade test only: in-memory PostgreSQL-mode H2 standing in for the prod DB.
    testImplementation("com.h2database:h2:2.3.232")
    // Real-PostgreSQL round-trip for the jsonb journal (H2 cannot create jsonb tables) — @Tag("docker"),
    // excluded from the normal suite below; opt-in via :storage:postgresTest.
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.3")
}

// Docker-less machines stay green: the default suite excludes @Tag("docker").
tasks.test {
    useJUnitPlatform { excludeTags("docker") }
}

// Opt-in real-PostgreSQL round-trip (requires a Docker daemon; assumption-skips without one).
// One green run is REQUIRED before Gate B trusts the direction_evaluations fixture export.
tasks.register<Test>("postgresTest") {
    description = "Runs the @Tag(\"docker\") Testcontainers-PostgreSQL round-trip tests"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("docker") }
}
