package com.marketdump.core.config

object SymbolSlugMap {
    private val slugToSymbol: Map<String, String> = mapOf(
        "bitcoin" to "BTCUSDT",
        "ethereum" to "ETHUSDT",
        "solana" to "SOLUSDT",
        "binancecoin" to "BNBUSDT",
        "ripple" to "XRPUSDT",
        "cardano" to "ADAUSDT",
        "avalanche" to "AVAXUSDT",
        "chainlink" to "LINKUSDT",
    )
    private val symbolToSlug: Map<String, String> =
        slugToSymbol.entries.associate { (k, v) -> v to k }

    fun tradingSymbolForSlug(slug: String): String? =
        slugToSymbol[slug.trim().lowercase()]

    fun slugForTradingSymbol(symbol: String): String? =
        symbolToSlug[symbol.trim().uppercase()]

    fun knownSlugs(): Set<String> = slugToSymbol.keys

    fun knownTradingSymbols(): Set<String> = symbolToSlug.keys
}
