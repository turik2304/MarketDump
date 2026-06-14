package com.marketdump.core.model

/**
 * Source system that produced a market event.
 */
enum class DataSource {
    BYBIT,
    SANTIMENT,
    TELEGRAM,
    INTERNAL,
}

/**
 * Market or news sentiment.
 */
enum class Sentiment {
    BULLISH,
    BEARISH,
    NEUTRAL,
}

/**
 * Expected time window for an analysis result or trading decision.
 */
enum class TimeHorizon {
    SCALP,
    SHORT,
    MEDIUM,
    LONG,
}

/**
 * Priority tier used for monitored sources such as Telegram channels.
 */
enum class Priority {
    P0,
    P1,
    P2,
}

/**
 * Reason why a position or decision was closed.
 */
enum class ExitReason {
    STOP_LOSS,
    TAKE_PROFIT,
    MANUAL,
    TIMEOUT,
    SIGNAL_REVERSAL,
    RISK_RULE,
    UNKNOWN,
}

/**
 * Direction of a signal or position.
 */
enum class SignalDirection {
    LONG,
    SHORT,
    NEUTRAL,
    ;

    /** Inverse market direction: LONG↔SHORT; NEUTRAL is its own inverse. */
    fun opposite(): SignalDirection = when (this) {
        LONG -> SHORT
        SHORT -> LONG
        NEUTRAL -> NEUTRAL
    }
}

/**
 * Overall severity for a risk evaluation.
 */
enum class RiskLevel {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL,
}

/**
 * Execution state returned by a trade executor.
 */
enum class ExecutionStatus {
    ACCEPTED,
    PARTIALLY_FILLED,
    FILLED,
    CANCELLED,
    REJECTED,
    FAILED,
}

/**
 * Trading operating mode.
 */
enum class TradingMode {
    PAPER,
    LIVE,
}

/**
 * Bybit environment mode.
 */
enum class BybitMode {
    DEMO,
    PRODUCTION,
}

/**
 * System autonomy phase defining human oversight level (ADR-001 §10.1).
 */
enum class OperatingPhase {
    PAPER_SUPPORT,
    SUPERVISED_LIVE,
    FULL_AUTO,
}

/**
 * Condition that triggered a fallback action (ADR-001 §10.2).
 */
enum class FallbackTrigger {
    DAILY_LOSS_EXCEEDED,
    WEEKLY_LOSS_EXCEEDED,
    // Loop 25: a cluster of STOP_LOSS closes within a short rolling window (whipsaw chop) → halt new opens
    // for a cooldown, then auto-clear. The Freqtrade StoplossGuard analogue. Flag-gated (PAPER+DEMO only).
    LOSS_CLUSTERING,
    INSUFFICIENT_OUTCOMES,
    CALIBRATION_DRIFT,
    AI_PROVIDERS_UNAVAILABLE,
    DATA_SOURCE_UNAVAILABLE,
    EXCHANGE_INCIDENT,
    LIVE_UNDERPERFORMS_PAPER,
}

/**
 * Resulting operating constraint after a fallback trigger fires (ADR-001 §10.2).
 */
enum class FallbackMode {
    NORMAL,
    TRADING_HALTED,
    FROZEN_POLICY,
    RISK_ONLY,
    ALERT_ONLY,
    DEGRADED_DATA,
}

/**
 * Outcome status of a decision evaluation (ADR-001 §8.3).
 */
enum class DecisionStatus {
    TRADE,
    NO_TRADE,
    REQUIRES_APPROVAL,
    BLOCKED_BY_FALLBACK,
}

/**
 * Asset eligibility classification (ADR-001 §9.5).
 */
enum class AssetCategory {
    ELIGIBLE,
    EXCLUDED_MEMECOIN,
    EXCLUDED_LEVERAGED,
    EXCLUDED_REBASING,
    EXCLUDED_LOW_LIQUIDITY,
    EXCLUDED_NEW_LISTING,
}

/**
 * Broad market regime for regime-aware retrieval and calibration (ADR-001 §11).
 */
enum class MarketRegime {
    TRENDING_UP,
    TRENDING_DOWN,
    RANGING,
    HIGH_VOLATILITY,
    LOW_VOLATILITY,
    UNKNOWN,
}

/**
 * Direction of trade action used by fallback gating (ADR-005 §4.7).
 * Closes remain allowed under loss-trigger fallbacks; opens do not.
 */
enum class TradeAction {
    OPEN,
    CLOSE,
}
