package com.marketdump.bybit.client

import com.marketdump.core.model.SignalDirection

/**
 * Maps between Bybit's string-based side ("Buy"/"Sell") and core's [SignalDirection].
 *
 * Centralizes all Bybit side string constants to avoid magic strings across the module.
 */
internal object BybitSide {
    const val BUY = "Buy"
    const val SELL = "Sell"

    fun fromDirection(direction: SignalDirection): String = when (direction) {
        SignalDirection.LONG -> BUY
        SignalDirection.SHORT -> SELL
        SignalDirection.NEUTRAL -> throw IllegalArgumentException("Cannot map NEUTRAL to a Bybit side")
    }

    fun toDirection(side: String): SignalDirection = when (side) {
        BUY -> SignalDirection.LONG
        SELL -> SignalDirection.SHORT
        else -> throw IllegalArgumentException("Unknown Bybit side: $side")
    }

    fun opposite(side: String): String = when (side) {
        BUY -> SELL
        SELL -> BUY
        else -> throw IllegalArgumentException("Unknown Bybit side: $side")
    }

    fun isLong(side: String): Boolean = side == BUY
}
