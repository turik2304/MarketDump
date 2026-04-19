package com.marketdump.app

import com.marketdump.core.model.PortfolioBalance
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant

/**
 * Cached runtime state consumed by [HealthHttpServer] (Phase 3b-ops).
 *
 * Why cached: the HTTP handler must not call [com.marketdump.core.api.TradeExecutor]
 * because exchange I/O on the health path can hang or fail exactly when an
 * oncall needs visibility most. [AnalysisCycleWorker] already fetches the
 * balance once per cycle; it updates this snapshot after that call so
 * `/status` reports a known-good value + its age.
 */
class RuntimeSnapshot {

    data class Portfolio(
        val balance: PortfolioBalance,
        val updatedAt: Instant,
    )

    private val portfolioRef = AtomicReference<Portfolio?>(null)

    fun updatePortfolio(balance: PortfolioBalance, at: Instant) {
        portfolioRef.set(Portfolio(balance, at))
    }

    fun portfolio(): Portfolio? = portfolioRef.get()
}
