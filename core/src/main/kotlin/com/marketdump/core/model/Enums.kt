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

/**
 * Which subsystem resolves the trade DIRECTION (v2 engine rebuild). COMMITTEE is the
 * 3-LLM consensus path (v1, default); TREND is the mechanical 4h-slope rule. Selecting
 * TREND removes AI providers from the trade path entirely.
 */
enum class DirectionSourceKind {
    COMMITTEE,
    TREND,
}

/**
 * Mechanical trend-rule variant (v2). FOUR_HOUR = sign of the 4h least-squares slope;
 * FOUR_HOUR_DAILY_AGREEMENT additionally requires the 1d slope to agree on sign.
 * The deployed variant + slope floor are frozen by the offline Gate-B sweep before any flip.
 */
enum class TrendVariant {
    FOUR_HOUR,
    FOUR_HOUR_DAILY_AGREEMENT,
}

/**
 * Entry execution style (v2). MARKET is the v1 taker path (default). MAKER_FIRST is the
 * post-only bounded-chase machinery (Increment 2); until that ships, selecting it only
 * passes boot validation in PAPER+DEMO and stamps decisions — the executor still routes MARKET.
 */
enum class ExecutionMode {
    MARKET,
    MAKER_FIRST,
}

/**
 * How a (simulated or live) trade resolved — selects the exit-leg execution cost
 * (e.g. maker-limit TP vs taker-market SL) in the backtest cost model. UNRESOLVED
 * marks horizon-capped mark-to-market exits; REVERSAL marks signal-driven closes.
 */
enum class ExitKind {
    TP,
    SL,
    UNRESOLVED,
    REVERSAL,
}
