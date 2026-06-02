package com.marketdump.bybit.market

import com.marketdump.bybit.client.BybitRestClient
import com.marketdump.core.api.KlineProvider
import com.marketdump.core.config.BybitApiCredentials
import com.marketdump.core.model.BybitMode
import io.ktor.client.HttpClient

/**
 * Builds a [KlineProvider] that reads ONLY public market data (`/v5/market/kline`) and needs NO API
 * credentials — for offline tools such as the exit-rule backtest, which page weeks of historical
 * candles but never touch an account or place an order.
 *
 * The client is constructed with BLANK keys, so it physically cannot sign a private request: any
 * attempt to call an authenticated endpoint would fail signing rather than reach the exchange. This
 * keeps the backtest paper-safe by construction — there is no key with which to trade.
 *
 * [mode] selects only the host. Defaults to [BybitMode.DEMO] (`api-demo.bybit.com`), which serves the
 * same real public market data as production; callers needing deeper history may pass
 * [BybitMode.PRODUCTION] (still public, still keyless).
 */
fun bybitPublicKlineProvider(
    httpClient: HttpClient,
    mode: BybitMode = BybitMode.DEMO,
): KlineProvider {
    val publicOnly = BybitApiCredentials(
        mode = mode,
        apiKey = "",
        secretKey = "",
        source = "PUBLIC_NO_AUTH",
    )
    return BybitKlineProvider(BybitRestClient(httpClient, publicOnly))
}
