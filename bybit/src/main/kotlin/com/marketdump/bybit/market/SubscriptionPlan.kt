package com.marketdump.bybit.market

import com.marketdump.core.config.AppConfig

/**
 * Defines which symbols and WebSocket topics the Bybit collector subscribes to.
 *
 * Symbol universe comes from [AppConfig] (single source of truth).
 * Primary symbols get full coverage: klines, tickers, liquidations.
 * Secondary symbols get tickers only.
 * Private topics: order, execution, position, wallet.
 */
internal class SubscriptionPlan(config: AppConfig) {

    val primarySymbols: List<String> = config.primarySymbols
    val secondarySymbols: List<String> = config.secondarySymbols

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
