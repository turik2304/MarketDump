package com.marketdump

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

fun main() {
    logger.info { "Starting MarketDump core foundation." }
    println("MarketDump core foundation is ready.")
}
