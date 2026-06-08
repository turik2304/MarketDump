package com.marketdump.strategy

import com.marketdump.core.api.DecisionOutcomeRepository
import com.marketdump.core.api.RiskManager
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DecisionOutcome
import com.marketdump.core.model.FallbackMode
import com.marketdump.core.model.FallbackState
import com.marketdump.core.model.FallbackTrigger
import com.marketdump.core.model.PortfolioBalance
import com.marketdump.core.model.Position
import com.marketdump.core.model.ProposedDecision
import com.marketdump.core.model.RiskAssessment
import com.marketdump.core.model.RiskLevel
import com.marketdump.core.model.TradeAction
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Implements all hard risk rules from ADR-001 §9.1.
 * Rules are non-negotiable — AI cannot override them.
 */
internal class RiskManagerImpl(
    private val config: AppConfig,
    private val positionSizer: PositionSizer,
    private val fallbackRegistry: FallbackStateRegistry,
    private val assetEligibility: AssetEligibilityService,
    private val outcomeRepo: DecisionOutcomeRepository,
    // Loop 25 anti-whipsaw restraint. Defaulted-null so existing 5-arg test constructions keep
    // compiling and the OFF path is a pure no-op (null → `?.` short-circuits every hook below).
    private val antiWhipsaw: AntiWhipsawRestraint? = null,
) : RiskManager {

    private val mutex = Mutex()
    private val cooldowns = mutableMapOf<String, Instant>()

    override suspend fun assess(
        decision: ProposedDecision,
        portfolioBalance: PortfolioBalance,
        openPositions: List<Position>,
    ): RiskAssessment {
        val reasons = mutableListOf<String>()
        val blockingRules = mutableListOf<String>()

        // Rule 1: Asset eligibility
        if (!assetEligibility.isEligible(decision.symbol)) {
            blockingRules.add("Asset ${decision.symbol} not in eligible universe")
        }

        // Rule 2: Trading allowed (no halt fallbacks)
        if (!isTradingAllowed(decision.symbol)) {
            blockingRules.add("Trading halted by fallback state")
        }

        // Rule 3: Cooldown
        if (isInCooldown(decision.symbol)) {
            blockingRules.add("Symbol ${decision.symbol} in cooldown period")
        }

        // Rule 3b: Anti-whipsaw per-symbol post-STOP_LOSS cooldown (Loop 25, flag-gated; OFF → no-op).
        // assess() runs only on the flat-symbol OPEN path (DecisionEngineImpl), so this gates OPENs
        // only — held positions/closes never reach here. The GLOBAL loss-clustering breaker needs no
        // rule here: it's enforced upstream at DecisionEngineImpl's open fallback gate via
        // LOSS_CLUSTERING → TRADING_HALTED.
        if (antiWhipsaw?.symbolCooldownActive(decision.symbol) == true) {
            blockingRules.add("Symbol ${decision.symbol} in anti-whipsaw cooldown (recent STOP_LOSS)")
        }

        // Rule 4: Stop-loss required
        if (decision.stopLossPrice <= 0) {
            blockingRules.add("Stop-loss price required")
        }

        // Effective size: PositionSizer sizes by stop distance and caps at maxPositionSize; the actual
        // order uses this, so the risk / exposure / leverage rules below are evaluated against it (not the
        // raw requested size). A wide SL shrinks the position to hold risk at target; a tight (ATR) SL
        // caps at maxPositionSize.
        val recommendedSize = positionSizer.calculate(
            portfolioBalance.totalEquityUsd,
            decision.entryPrice,
            decision.stopLossPrice,
        )
        val effectiveSize = minOf(
            decision.requestedPositionSizePercent,
            recommendedSize,
            config.maxPositionSizePercent,
        )

        // Rule 5: Max risk per trade (1% portfolio). Compare the EFFECTIVE size with a float epsilon so a
        // trade whose risk lands exactly on the cap (e.g. 20% SL × 5% size = 1.00%) is not spuriously
        // rejected by binary-float noise.
        val slDistance = abs(decision.entryPrice - decision.stopLossPrice)
        if (slDistance > 0 && decision.entryPrice > 0) {
            val riskPercent = (slDistance / decision.entryPrice) * effectiveSize
            if (riskPercent - config.maxRiskPerTradePercent > RISK_EPSILON) {
                // %.4f (not %.2f): risk lands a hair over the cap (e.g. tick-rounded stop), so a 2-decimal
                // render printed a misleading "1.00% exceeds 1.0%". 4 decimals show the real overage honestly.
                blockingRules.add("Risk per trade ${String.format("%.4f", riskPercent)}% exceeds max ${config.maxRiskPerTradePercent}%")
            }
        }

        // Rule 6: Max position size (5% portfolio)
        if (decision.requestedPositionSizePercent > config.maxPositionSizePercent) {
            reasons.add("Position size capped from ${decision.requestedPositionSizePercent}% to ${config.maxPositionSizePercent}%")
        }

        // Rule 7: Max total exposure (30% portfolio)
        val currentExposure = openPositions.sumOf { it.size * it.entryPrice } / portfolioBalance.totalEquityUsd * 100
        val newExposure = currentExposure + effectiveSize
        if (newExposure > config.maxTotalExposurePercent) {
            blockingRules.add("Total exposure ${String.format("%.1f", newExposure)}% would exceed max ${config.maxTotalExposurePercent}%")
        }

        // Rule 8: Max leverage
        val requestedLeverage = if (decision.entryPrice > 0) {
            (effectiveSize / 100.0) * portfolioBalance.totalEquityUsd / (portfolioBalance.availableBalanceUsd.coerceAtLeast(1.0))
        } else 0.0
        if (requestedLeverage > config.maxLeverage) {
            blockingRules.add("Effective leverage ${String.format("%.1f", requestedLeverage)}x exceeds max ${config.maxLeverage}x")
        }

        // Rule 9: Correlated exposure
        val correlatedUsd = correlatedExposure(decision.symbol, openPositions)
        val correlatedPercent = if (portfolioBalance.totalEquityUsd > 0) {
            correlatedUsd / portfolioBalance.totalEquityUsd * 100
        } else 0.0
        if (correlatedPercent > config.maxTotalExposurePercent * 0.5) {
            reasons.add("High correlated exposure: ${String.format("%.1f", correlatedPercent)}%")
        }

        val approved = blockingRules.isEmpty()
        val riskScore = if (approved) {
            (reasons.size * 0.2).coerceAtMost(1.0)
        } else 1.0

        val level = when {
            blockingRules.isNotEmpty() -> RiskLevel.CRITICAL
            reasons.size >= 2 -> RiskLevel.HIGH
            reasons.isNotEmpty() -> RiskLevel.MEDIUM
            else -> RiskLevel.LOW
        }

        val requiresManualApproval = config.operatingPhase == com.marketdump.core.model.OperatingPhase.SUPERVISED_LIVE &&
            effectiveSize > config.manualApprovalThresholdPercent

        return RiskAssessment(
            approved = approved,
            riskScore = riskScore,
            level = level,
            reasons = reasons + blockingRules,
            recommendedPositionSizePercent = effectiveSize,
            blockingRules = blockingRules,
            requiresManualApproval = requiresManualApproval,
        )
    }

    override suspend fun recordOutcome(outcome: DecisionOutcome) {
        val (dailyLossPct, weeklyLossPct) = computeAndUpdate()
        // Loop 25: arm/refresh the loss-clustering breaker from the just-persisted outcome (OFF → no-op).
        antiWhipsaw?.onOutcome(outcome)
        logger.info {
            "Outcome ${outcome.decisionId}: trade=${"%.2f".format(outcome.pnlPercent)}% " +
                "portfolio-daily=${"%.2f".format(dailyLossPct)}% " +
                "portfolio-weekly=${"%.2f".format(weeklyLossPct)}%"
        }
    }

    override suspend fun recomputeLossFallbacks() {
        computeAndUpdate()
        // Loop 25: restart-safe recompute of the loss-clustering breaker (idempotent; OFF → no-op).
        antiWhipsaw?.recompute()
    }

    private suspend fun computeAndUpdate(): Pair<Double, Double> {
        val now = Clock.System.now()
        val dailyLossPct = portfolioLossPercent(outcomeRepo.findSince(now - 24.hours))
        val weeklyLossPct = portfolioLossPercent(outcomeRepo.findSince(now - 7.days))

        updateFallback(
            trigger = FallbackTrigger.DAILY_LOSS_EXCEEDED,
            active = dailyLossPct < -config.maxDailyLossPercent,
        )
        updateFallback(
            trigger = FallbackTrigger.WEEKLY_LOSS_EXCEEDED,
            active = weeklyLossPct < -config.maxWeeklyLossPercent,
        )
        return dailyLossPct to weeklyLossPct
    }

    private fun portfolioLossPercent(outcomes: List<DecisionOutcome>): Double =
        outcomes.sumOf { o ->
            if (o.portfolioEquityAtClose > 0) o.pnlAbsolute / o.portfolioEquityAtClose * 100
            else 0.0
        }

    private suspend fun updateFallback(trigger: FallbackTrigger, active: Boolean) {
        val isActive = fallbackRegistry.activeStates().any { it.trigger == trigger }
        when {
            active && !isActive -> fallbackRegistry.activate(trigger)
            !active && isActive -> fallbackRegistry.deactivate(trigger)
            else -> {}
        }
    }

    override suspend fun isTradingAllowed(symbol: String, action: TradeAction): Boolean {
        val states = fallbackRegistry.activeStates()
        return states.none { state -> blocksAction(state.mode, action) }
    }

    private fun blocksAction(mode: FallbackMode, action: TradeAction): Boolean = when (action) {
        // ADR-005 §4.7: opens blocked under any halt-like or info-dependent state.
        // FROZEN_POLICY blocks opens under this table — a deliberate change from the
        // prior permissive behavior so that calibration drift / insufficient outcomes
        // do not let the system open new positions on defaults alone.
        TradeAction.OPEN -> when (mode) {
            FallbackMode.TRADING_HALTED,
            FallbackMode.RISK_ONLY,
            FallbackMode.ALERT_ONLY,
            FallbackMode.FROZEN_POLICY -> true
            FallbackMode.NORMAL,
            FallbackMode.DEGRADED_DATA -> false
        }
        // ADR-005 §4.7: closes blocked only when the AI signal source is gone
        // (RISK_ONLY) or the exchange is unsafe (ALERT_ONLY). Risk-reducing closes
        // remain available during loss halts, calibration freezes, and degraded data.
        TradeAction.CLOSE -> when (mode) {
            FallbackMode.RISK_ONLY,
            FallbackMode.ALERT_ONLY -> true
            FallbackMode.NORMAL,
            FallbackMode.TRADING_HALTED,
            FallbackMode.FROZEN_POLICY,
            FallbackMode.DEGRADED_DATA -> false
        }
    }

    override suspend fun activateFallback(trigger: FallbackTrigger, durationMs: Long?) =
        fallbackRegistry.activate(trigger, durationMs)

    override suspend fun deactivateFallback(trigger: FallbackTrigger) =
        fallbackRegistry.deactivate(trigger)

    override suspend fun activeFallbackStates(): List<FallbackState> =
        fallbackRegistry.activeStates()

    override suspend fun isEligibleAsset(symbol: String): Boolean =
        assetEligibility.isEligible(symbol)

    override suspend fun correlatedExposure(symbol: String, openPositions: List<Position>): Double {
        // Simple: same-symbol positions count as correlated
        // TODO: Add sector/chain correlation when data available
        return openPositions
            .filter { it.symbol == symbol }
            .sumOf { it.size * it.entryPrice }
    }

    override suspend fun isInCooldown(symbol: String): Boolean = mutex.withLock {
        val cooldownUntil = cooldowns[symbol] ?: return false
        if (Clock.System.now() >= cooldownUntil) {
            cooldowns.remove(symbol)
            false
        } else true
    }

    override suspend fun setCooldown(symbol: String) = mutex.withLock {
        cooldowns[symbol] = Clock.System.now() + kotlin.time.Duration.parse("${config.cooldownMinutes}m")
    }

    private companion object {
        /** Float tolerance so a risk-per-trade that equals the cap (e.g. 1.00% vs 1.0%) isn't false-blocked. */
        const val RISK_EPSILON = 1e-9
    }
}
