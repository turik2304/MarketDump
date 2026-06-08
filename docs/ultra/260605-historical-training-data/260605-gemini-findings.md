# Deep Research: Historical Data & Statistical Validity

> Provided inline by Gemini (llm-proxy) — it lacked file-write tools in its environment, so Claude saved its output here verbatim.

## 1. Data Reality-Check (Verification against Authoritative Sources)

*   **Bitcoin (BTC):** Mt. Gox launched its exchange on July 17, 2010. The first trade was at $0.049. While daily OHLC data exists from 2010, the market was illiquid and high-quality granular tick/volume data only reliably begins post-2013.
*   **Ethereum (ETH):** The Ethereum mainnet launched and the genesis block was mined on **July 30, 2015**. The premise of using "ETH 2010 year" data is invalid, as the asset did not exist.
*   **Santiment:** Founded in 2016.
    *   *Coverage:* On-chain BTC data goes back to 2009, and ETH to 2015. However, their flagship Social Data only began tracking in 2016–2017.
    *   *Access/Pricing:* Access is via GraphQL (`SanAPI`). A "Sanbase Max" plan (~$249/mo) limits historical data depth to 5 years. Accessing the full 2010–present history requires the Business plan ($1,600+/month).
*   **Bybit:** Founded in **March 2018**.
    *   *Coverage:* Historical API V5 data (Klines, Funding Rates, Open Interest) goes back strictly to the launch date of the specific symbol (e.g., late 2018 for BTC inverse perps, ~2020 for USDT perps). It is impossible to get Bybit data prior to 2018.

## 2. Labeling, Leakage & Validity

If we attempt to build "trained data" from this history, we encounter critical quant trading hazards:

*   **Regime Shift (The biggest hazard):** Training an engine on 2010–2015 BTC microstructure (dominated by retail miners, Mt. Gox bots, and zero institutional liquidity) is actively harmful for a bot designed to trade 2024 perpetual futures. The market mechanics are entirely different.
*   **Look-ahead Bias:** Many derived metrics from providers like Santiment (e.g., MVRV, NVT) are subject to revision or are calculated using data that wasn't actually available *point-in-time* at the historical timestamp.
*   **Labeling Complexities:** In crypto perps, labeling "optimal action" based purely on forward spot price change is insufficient. The label must incorporate funding rate bleed, slippage, and most importantly, intra-bar liquidation wicks that would trigger a stop-loss before the price reaches the target.
*   **Validation:** Naive K-fold cross-validation will leak future volatility regimes into the past. Strict walk-forward optimization with purged/embargoed paths is mandatory to prove the signal actually works.
