package com.marketdump.bybit.market

/**
 * Defines which symbols and WebSocket topics the Bybit collector subscribes to.
 *
 * Primary symbols (BTC, ETH) get full coverage: klines, tickers, liquidations.
 * Secondary symbols get tickers only.
 * Private topics: order, execution, position, wallet.
 */
internal object SubscriptionPlan {

    val primarySymbols = listOf("BTCUSDT", "ETHUSDT")
    val secondarySymbols = listOf("SOLUSDT", "BNBUSDT", "XRPUSDT", "ADAUSDT", "AVAXUSDT", "LINKUSDT")

    val allSymbols: List<String> get() = primarySymbols + secondarySymbols

    fun publicTopics(): List<String> = buildList {
        for (symbol in primarySymbols) {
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
