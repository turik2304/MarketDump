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
    implementation(libs.logstash.logback.encoder)
    runtimeOnly(libs.logback.classic)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.3")
}
