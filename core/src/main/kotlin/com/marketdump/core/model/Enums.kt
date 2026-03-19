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
