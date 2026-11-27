# R6: What a sub-$10k systematic crypto account can realistically earn

Web research, 2026-11-27. Tags: VERIFIED (read in the primary source cited); UNVERIFIED (secondary) (read in an opened secondary report of someone else's data; nothing here rests on a search snippet alone); INFERENCE (my arithmetic or reasoning). "Own calculation" = computed from Bybit's public API on 2026-11-27 [1]: data VERIFIED, statistics INFERENCE.

Headline: market-neutral crypto funds returned about 11-14% in 2025 and 2-5% in 2026 to date, against a 3-month T-bill near 4%; directional funds lost about 10% in 2025. At $2k-$10k, minimum order sizes do not block a 10-20 coin book and a bare stack costs about $6 a month, but niche yields were low over the last 12 months, fee rebates are gated to institutional volume, and I found no independent record of realised retail grid-bot or Hummingbot returns.

## 1. Professional returns (upper bound)

Galaxy VisionTrack crypto hedge fund indices, equal-weighted and "Net of All Fees" [2], "as of October 2026, estimates included" (VERIFIED [3]):

| Index | 2022 | 2023 | 2024 | 2025 | 2026 to Oct |
|---|---|---|---|---|---|
| Market Neutral | -2.20% | 15.20% | 21.79% | 11.70% | 4.62% |
| Quantitative | -26.62% | 55.87% | 60.82% | -9.95% | -8.77% |
| Bitcoin | -64.23% | 155.90% | 121.09% | -6.40% | -11.46% |

- INFERENCE: compounded over 2022-2025, Market Neutral made 11.3% a year and Quantitative 13.4%. The 2026 column predates November, when BTC fell a further 21% (own calculation).
- Other providers, UNVERIFIED (secondary). Crypto Insights Group: market-neutral +14.11% in 2025 and +2.15% in 2026 to May, directional -10.1% in 2025 [4]; quant directional +30.2% from January 2025 to August 2026, which conflicts with VisionTrack [5]. Bloomberg: market-neutral "up about 14.4%" in 2025 [6]. HFR Cryptocurrency Index +8.09% in 2025 [7]; BarclayHedge Cryptocurrency Traders Index -12.32% [8].
- Sharpe ratios: none published by the providers I could open. INFERENCE from VisionTrack Market Neutral's calendar-year returns: a crude 1.2-1.4 for 2018-2025, about 0.75 over T-bills for 2022-2025.
- Reliability (VERIFIED): the index is opt-in and restated (Market Neutral 2023 was 18.48% in Galaxy's 2024 report, now 15.20%), and "250 of 715 crypto-dedicated hedge funds closed from May 2022 through December 2023" [9]. Providers differ widely: NilssonHedge's market-neutral index reached "approximately 175.01" by January 2026 from 100 in December 2018 (chart alt text [10]), about 8% a year against about 21% for VisionTrack Market Neutral over 2019-2025 (INFERENCE).
- Venue marketing: Bybit, citing 1Token's 25-team 2025 index, reports delta-neutral "monthly gains ranging from 0.43% to 1.42%" (VERIFIED as claim [11]).

## 2. Small-capacity niches

### 2a. Altcoin funding dispersion and cross-exchange funding arbitrage

| Source | For | Against |
|---|---|---|
| He et al., Binance 2020 to March 2024, perp-spot arbitrage at the retail fee tier (VERIFIED [12]) | full-sample Sharpe 1.80 BTC, 2.55 ETH, 4.84 BNB, 3.58 DOGE | excess return in 2022 and 2023: 0.28% and 1.11% (BTC), 1.19% and 1.81% (ETH), 1.53% and 0.68% (DOGE) |
| Zhivkov, 26 venues over eight days (VERIFIED [13]) | "17% of observations exhibit economically significant arbitrage spreads (>=20 basis points)" | "only 40% of top opportunities generate positive returns after transaction costs and spread reversals" |
| BitMEX (VERIFIED as claim [14]) | | yields "falling toward 4 percent and often below prevailing U.S. Treasury rates by mid-year" 2025 |
| Own calculation, Bybit, 12 months to 2026-11-27 | funding rank persists: the prior-month top quintile beat the all-alt average in 10 of 11 months | that quintile collected 7.4% annualised on perp notional before fees and hedge costs, with 2 negative months |

Typical yield, own calculation, gross funding received by a short over those 12 months: BTC +2.86%, ETH +2.41%; 55 liquid alts: median +1.5%, 90th percentile +4.1%, 42% negative, worst -96% (MOVE, INIT). Of 514 crypto perps on 2026-11-27, 19 had funding above 20% annualised; their median open interest was $1.2m. Caveats: universe chosen on today's turnover, one venue, a falling market.

Loss modes: funding sign flips (cap of +/-2% or more per interval on 369 of 514 Bybit crypto perps, own calculation); squeezes, ADL, forced settlement and collateral depegs (section 5).

### 2b. Exchange incentive programmes

- Bybit's Market Maker Incentive Program is "designed to reward high-performing institutional participants": perp tier MM1 needs a weighted maker share of at least 0.03%, spot MM1 "30-day USDT trading volume > $25M" (VERIFIED [15]).
- Hyperliquid: base fees 0.045% taker, 0.015% maker; first discount above $5M of 14-day volume, 500 times a $10k account (INFERENCE); maker rebates start above 0.5% of venue maker volume (VERIFIED [16]).
- Lighter: "Standard Accounts pay no maker or taker fees on regular orders", with 300 ms taker and cancel latency (VERIFIED [17]).
- Points: Hyperliquid's November 2024 airdrop reached 94,000 wallets, average 2,915.66 HYPE, median 64.53 HYPE, "nearly $400" (UNVERIFIED (secondary) [18]).
- Trading competitions: no independent evidence on participant outcomes found.

### 2c. Grid and market-making bots

- Chen et al.: for traditional grid trading, under simple assumptions, "its expected return is essentially zero" (VERIFIED [19]).
- Bybit's "Grid APR" annualises realised grid profit only: its example turns one completed grid in 24 hours into "528.42%" and notes that a falling base token "will cause the total profit to turn negative" (venue documentation, VERIFIED [20]).
- Hummingbot: "users could potentially earn 10-50% from liquidity mining", from a simulation (vendor claim, 2019, VERIFIED as claim [21]).
- Nearest independent realised result, for a different passive product: Uniswap v3 liquidity providers in 17 pools earned $199.3m in fees against $260.1m of impermanent loss (VERIFIED [22]).
- Not found: independent realised-return data for exchange grid-bot or Hummingbot users.

### 2d. Passive hurdle

| Hurdle | Level | Tag |
|---|---|---|
| 3-month T-bill | 4.36% on 2026-11-24; average 4.07% in 2025, 3.71% in January-October 2026 [23] | VERIFIED; averages INFERENCE |
| Bybit Earn USDT flexible | 1.9% (6.9% on the first 100 USDT) [1] | VERIFIED |
| Binance Simple Earn USDT | about 2%, plus a 3% bonus on the first 800 USDT until 2026-12-11 [24] | VERIFIED |
| BTC buy and hold | -6.33% in 2025 [25]; -29.9% in 2026 to 2026-11-27 (about $61,400); volatility 42-45% annualised; -53% from the October 2025 peak close to the June 2026 low | 2025 VERIFIED; rest own calculation |

INFERENCE: on $10k, T-bills pay about $436 a year and Bybit flexible USDT about $195.

## 3. Fixed costs

- Hosting: DigitalOcean $4-$6 a month; Hetzner from EUR 5.49 (VERIFIED [26]). Bybit market data: free, no API key (VERIFIED by use [1]).
- INFERENCE: $6 a month is 0.7% a year of $10k and 3.6% of $2k. $490 a month is $5,880 a year: 58.8% of $10k, 13.5 times its T-bill income.
- Carver: "SPEED LIMIT: DO NOT SPEND MORE THAN ONE THIRD OF YOUR EXPECTED PRE-COST RETURNS ON COSTS"; "Smaller traders have linear trading costs" (VERIFIED [27]). INFERENCE: his rule covers trading and holding costs; applied to fixed overhead too, $5,880 a year needs $17,640 of expected pre-cost profit (176% of $10k) and $72 a year needs 2.2%.
- Carver on futures: "Capital of $10,000: Three instruments"; rule-of-thumb Sharpe 0.35 for one instrument, 0.61 for eight (VERIFIED [28]).
- QuantInsti: "Running an automated strategy has costs that don't shrink with your account"; in its example a Rs 1 lakh account pays "about 17% of its value each year", a Rs 10 lakh account "under 2%" (VERIFIED [29]).

## 4. Minimum order sizes (2026-11-27)

| Venue | BTC perp | ETH perp | Alt perps | Tag |
|---|---|---|---|---|
| Bybit | 0.001 BTC, about $61 | 0.01 ETH, about $17 | 5 USDT effective minimum on 97.5% of 839 USDT perps | VERIFIED [1]; share is own calculation |
| Binance USDS-M | 50 USDT notional, 0.001 BTC step | 20 USDT | 5 USDT on 516 of 522 USDT perps | VERIFIED [30] |
| OKX | 0.0001 BTC, about $6 | 0.001 ETH, about $1.70 | DOGE: 10 DOGE | VERIFIED [31] |
| Hyperliquid | "Order must have minimum value of $10." | same | same | VERIFIED [16] |

INFERENCE: 20 coins is $100 a coin at $2k and $500 at $10k, 10 to 100 times the $5-$10 minimums (half that with two legs per coin), so minimums do not prevent a 10-20 coin book. Granularity is the limit: BTC's $61 step on Bybit is 61% of a $100 slot, and a 5% rebalance of a $100 position is $5.

## 5. Stress events and hedged positions

- 2025-10-10 (over $19 billion liquidated in about a day), FTI Consulting: "ADL can involuntarily close profitable shorts, turning a hedged portfolio into a naked one"; "frozen exchange interfaces, prevented some traders from managing their risk dynamically or moving capital between exchanges" (VERIFIED [32]).
- Hyperliquid that day: "34,983 individual ADL executions across 19,337 distinct wallets and 162 tickers"; "Binance overutilized ADL far more than Hyperliquid" (VERIFIED, the author's estimates [33]).
- Collateral: USDe fell below $0.66 on Binance, which paid about $283M to users affected while holding USDe, BNSOL or WBETH as collateral (UNVERIFIED (secondary) [34]).
- Counter-evidence, UNVERIFIED (secondary): market-neutral fund indices rose in October 2025, about +2% [6] and +3.31%, although "Several neutral funds posted low- to mid-single-digit drawdowns" [35].
- Squeeze: Hyperliquid's XPL pre-launch perp spiked 2.5x on 2025-08-26, liquidating "over $17 million", mostly shorts (UNVERIFIED (secondary) [36]).
- Delisting: a Binance notice says it will "close all positions and conduct an automatic settlement" and that in the final hour "the Futures Insurance Fund will not be utilised" (VERIFIED [37]).
- Not found: any count of hedged or small retail delta-neutral accounts that lost money; the evidence is venue-level and anecdotal.

## Not found or not opened

- Eurekahedge crypto index (public page redirects to a subscriber platform); HFR and BarclayHedge primary pages (404 or redirect, figures via The Full FX); BitMEX's full report (404 on retry, press release used); 1Token's full report (DocSend).
- The shared web-search budget ran out before further searches on trading-competition outcomes and exchange outage statements.
- Bybit help pages, Binance Earn and the Zhivkov paper failed in the fetch tool; I read them in the in-app browser.

## Sources

1. Bybit public API v5, queried 2026-11-27: https://api.bybit.com/v5/market/tickers?category=linear ; https://api.bybit.com/v5/market/instruments-info?category=linear&limit=1000 ; https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT&limit=200 ; https://api.bybit.com/v5/market/kline?category=linear&symbol=BTCUSDT&interval=D&limit=1000 ; https://api.bybit.com/v5/earn/product?category=FlexibleSaving&coin=USDT
2. Galaxy VisionTrack, index methodology, opened 2026-11-27. https://visiontrack.galaxy.com/methodology
3. Galaxy VisionTrack, Crypto Hedge Fund Indices, "as of October 2026", opened 2026-11-27. https://visiontrack.galaxy.com/indices/
4. The Block, "The Funding: How crypto hedge funds are navigating weak markets" (Crypto Insights Group data), 2026-05-31. https://www.theblock.co/newsletters/the-funding/2026-05-31-the-funding-how-crypto-hedge-funds-are-navigating-weak-markets-403128
5. The Block, "The Funding: What has changed for crypto hedge funds since last October's crash?" (Crypto Insights Group data), 2026-10-06. https://www.theblock.co/newsletters/the-funding/2026-10-06-crypto-hedge-funds-performance-417863
6. Bloomberg via InvestmentNews, "Crypto chaos jolts hedge funds in worst year since 2022 crash", 2025-12-19. https://www.investmentnews.com/alternatives/crypto-chaos-jolts-hedge-funds-in-worst-year-since-2022-crash/263643
7. The Full FX, "Macro Funds End 2025 Strongly as Hedge Funds Thrive" (HFR data), updated 2026-01-13. https://thefullfx.com/macro-funds-end-2025-strongly-as-hedge-funds-thrive/
8. The Full FX, "CTAs End 2025 on a Positive Note" (BarclayHedge data), updated 2026-01-27. https://thefullfx.com/ctas-end-2025-on-a-positive-note/
9. Galaxy, "2024 Institutional Crypto Hedge Fund & Venture Report", data to 2023-12-31. https://glxy.galaxy.com/hubfs/Asset%20Management/VisionTrack/GLXY_2024_Whitepaper_VisionTrack.pdf
10. NilssonHedge, Crypto Market Neutral index page, charts to January 2026, opened 2026-11-27. https://nilssonhedge.com/index/crypto-index-2/crypto-market-neutral
11. Bybit press release on 1Token's 2025 Crypto Quant Strategy Index Report, 2026-03-17. https://www.bybit.com/en/press/post/bybit-institutional-demonstrates-structural-advantages-in-neutral-strategy-2025-crypto-quant-strategy-index-report-blt270db52b94cfacea
12. He, Manela, Ross, von Wachter, "Fundamentals of Perpetual Futures", arXiv 2212.06888v5, 2024-06-29, Tables 5 and 6. https://arxiv.org/html/2212.06888v5
13. Zhivkov, "The Two-Tiered Structure of Cryptocurrency Funding Rate Markets", Mathematics 14(2), 346, 2026-01-20. https://www.mdpi.com/2227-7390/14/2/346
14. BitMEX press release, "BitMEX Report Finds Crypto Perpetuals Enter Post-Yield Era", 2026-01-08, corrected 2026-01-09. https://www.aap.com.au/aapreleases/globenewswire1001158333/
15. Bybit Help Center, "Introduction to the Market Maker Incentive Program", updated 2026-10-21. https://www.bybit.com/en/help-center/article/Introduction-to-the-Market-Maker-Incentive-Program
16. Hyperliquid docs, "Fees" and "Error responses", opened 2026-11-27. https://hyperliquid.gitbook.io/hyperliquid-docs/trading/fees ; https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/error-responses
17. Lighter docs, "Trading Fees", opened 2026-11-27. https://docs.lighter.xyz/trading/trading-fees
18. ChainCatcher (Foresight News reprint of ASXN data), "Overview of HYPE airdrop data", 2024-12-02. https://chaincatcher.com/en/article/2154620
19. Chen, Chen, Jang, "Dynamic Grid Trading Strategy: From Zero Expectation to Market Outperformance", arXiv 2506.11921, 2025-06-13. https://arxiv.org/abs/2506.11921
20. Bybit Help Center, "P&L Calculations (Spot Grid Bot)", updated 2026-09-10. https://www.bybit.com/en/help-center/article/Profit-Loss-Calculations-Spot-Grid-Bot
21. Hummingbot, "Demystifying liquidity mining rewards", 2019-12-03. https://hummingbot.org/blog/demystifying-liquidity-mining-rewards/
22. Loesch, Hindman, Richardson, Welch, "Impermanent Loss in Uniswap v3", arXiv 2111.09192, 2021-11-17. https://arxiv.org/abs/2111.09192
23. FRED, DGS3MO (updated 2026-11-25) and TB3MS (monthly, to 2026-10). https://fred.stlouisfed.org/series/DGS3MO ; https://fred.stlouisfed.org/data/TB3MS.txt
24. Binance, Simple Earn page with campaign notice dated 2026-11-22, opened 2026-11-27. https://www.binance.com/en/earn/simple-earn?asset=USDT
25. DQYDJ, "2025 Bitcoin Return", 2026-01-01. https://dqydj.com/2025-bitcoin-return/
26. DigitalOcean Droplet pricing and Hetzner Cloud pricing (excluding VAT), opened 2026-11-27. https://www.digitalocean.com/pricing/droplets ; https://www.hetzner.com/cloud/regular-performance
27. Rob Carver, "How fast should we trade?", 2020-04-02. https://qoppac.blogspot.com/2020/04/how-fast-should-we-trade.html
28. Rob Carver, "Diversification and small account size", 2016-03-09. https://qoppac.blogspot.com/2016/03/diversification-and-small-account-size.html
29. QuantInsti (Ishan Shah), article on the capital needed for algorithmic trading, undated, data to September 2026. https://www.quantinsti.com/articles/capital-needed-algorithmic-trading/
30. Binance USDS-M Futures exchangeInfo, queried 2026-11-27. https://fapi.binance.com/fapi/v1/exchangeInfo
31. OKX public instruments API, queried 2026-11-27. https://www.okx.com/api/v5/public/instruments?instType=SWAP&instId=BTC-USDT-SWAP
32. FTI Consulting, "The Crypto Crash of October 2025: When Leverage Met Liquidity", 2025-12-24. https://www.fticonsulting.com/insights/articles/crypto-crash-october-2025-leverage-met-liquidity
33. Chitra, "Autodeleveraging: Impossibilities and Optimization", arXiv 2512.01112v3, 2026-02-16. https://arxiv.org/html/2512.01112v3
34. The Block, "Binance to compensate some users after several markets depeg", 2025-10-11, and "Binance pays $283 million in compensation following Friday's depegs", 2025-10-12. https://www.theblock.co/post/374278/binance-to-compensate-some-users-after-several-markets-depeg-there-are-no-excuses ; https://www.theblock.co/news/markets/2025-10-12-binance-pays-283-million-in-compensation-following-fridays-depegs-covering-user-losses-374295
35. Presto Research, "Crypto investor survey October 2025" (Otos Data), 2025-11-19. https://www.prestolabs.io/research/crypto-investor-survey-october-2025
36. The Block, "Hyperliquid to introduce new safeguards following crypto whale-driven XPL pre-market liquidations", 2025-08-27. https://www.theblock.co/amp/post/368486/hyperliquid-new-safeguards-following-whale-driven-xpl-pre-market-liquidations
37. Binance, "Binance Futures Will Delist Multiple Perpetual Contracts (2025-12-05)", published 2025-12-01. https://www.binance.com/en/support/announcement/746056ce732d43dda12c1e5ae1b7a059
