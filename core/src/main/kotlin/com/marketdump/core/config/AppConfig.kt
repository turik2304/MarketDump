package com.marketdump.core.config

import com.marketdump.core.model.BybitMode
import com.marketdump.core.model.TradingMode

private const val DEFAULT_PORTFOLIO_INITIAL_USD = 10_000.0

/**
 * Application-level configuration values shared across modules.
 */
object AppConfig {
    val tradingMode: TradingMode = TradingMode.PAPER

    const val portfolioInitialUsd: Double = DEFAULT_PORTFOLIO_INITIAL_USD

    val bybitMode: BybitMode = BybitMode.DEMO
}
