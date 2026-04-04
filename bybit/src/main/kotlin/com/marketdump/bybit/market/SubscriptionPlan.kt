package com.marketdump.bybit.market

internal object SubscriptionPlan {

    val primarySymbols = listOf("BTCUSDT", "ETHUSDT")
    val secondarySymbols = listOf("SOLUSDT", "BNBUSDT", "XRPUSDT", "ADAUSDT", "AVAXUSDT", "LINKUSDT")

    val allSymbols: List<String> get() = primarySymbols + secondarySymbols

    fun publicTopics(): List<String> = buildList {
        for (symbol in primarySymbols) {
            add("orderbook.50.$symbol")
            add("publicTrade.$symbol")
            add("kline.60.$symbol")
            add("kline.240.$symbol")
            add("tickers.$symbol")
            add("liquidation.$symbol")
        }
        for (symbol in secondarySymbols) {
            add("tickers.$symbol")
        }
    }

    val privateTopics = listOf("order", "execution", "position", "wallet")
}
