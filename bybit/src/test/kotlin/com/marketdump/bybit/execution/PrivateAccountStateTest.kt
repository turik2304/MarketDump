package com.marketdump.bybit.execution

import com.marketdump.bybit.client.WsPositionData
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PrivateAccountStateTest {

    private fun position(side: String, size: String) = WsPositionData(
        symbol = "BTCUSDT",
        side = side,
        size = size,
        entryPrice = "100",
        leverage = "10",
        positionValue = "1000",
        unrealisedPnl = "0",
        cumRealisedPnl = "0",
        takeProfit = "",
        stopLoss = "",
        liqPrice = "",
        markPrice = "100",
        positionIdx = 0,
        updatedTime = "0",
    )

    @Test
    fun `empty side with non-zero size is skipped, not crashed`() = runBlocking {
        // Bybit contract drift: size>0 with side="" must NOT reach BybitSide.toDirection (it throws on "").
        val state = PrivateAccountState()
        state.updatePosition(position(side = "", size = "0.5"))
        assertTrue(state.getOpenPositions().isEmpty(), "empty-side position must be skipped, not added")
    }

    @Test
    fun `valid Buy position is tracked`() = runBlocking {
        val state = PrivateAccountState()
        state.updatePosition(position(side = "Buy", size = "0.5"))
        assertEquals(1, state.getOpenPositions().size)
    }

    @Test
    fun `flat position (size 0) is removed`() = runBlocking {
        val state = PrivateAccountState()
        state.updatePosition(position(side = "Buy", size = "0.5"))
        state.updatePosition(position(side = "Buy", size = "0"))
        assertTrue(state.getOpenPositions().isEmpty())
    }
}
