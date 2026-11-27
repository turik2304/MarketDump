# R2: Funding and basis carry - returns and risks

Web research, 2026-11-27. Evidence only.

Headline: a short BTC or ETH perp earned 11-14% a year in funding on average since launch (2019-2020), 5% in 2025 and 2-3.5% over the last 12 months, below the 3-month T-bill (3.7%). Published Sharpe ratios for perp carry (3 to 12) come from samples that start in 2020 and assume maker fees or no costs.

Tags: VERIFIED = read in the cited source; "computed" = my arithmetic on data pulled from the cited public endpoint on 2026-11-27. Annualised funding is the plain sum of settlement rates, not compounded. Sources are paraphrased; the one direct quote is marked.

## 1. Mechanics on Bybit

- F = clamp[(P + clamp(I - P, +/-0.05%)) x 8/N, cap]. P is a time-weighted premium index, N the interval in hours, I is fixed at 0.01% per 8 hours. VERIFIED [1]. F is therefore exactly 0.01% while P is between -0.04% and +0.06%. INFERENCE.
- BTCUSDT and ETHUSDT settle every 8 hours (00:00, 08:00, 16:00 UTC). Only positions open at the timestamp pay or receive. A contract at its cap switches to hourly settlement. Cap: min((IMR - MMR) x 0.75, MMR), currently +/-0.333% per interval. VERIFIED [1][2][3].
- Spot as collateral: in cross margin all assets back derivatives at USD value times a collateral ratio. BTC and ETH are 95% on the help page, 98% (BTC) and 95-98% (ETH) in the live API. Liquidation starts when the account maintenance margin rate reaches 100%. VERIFIED [4][5].
- A losing short becomes an auto-borrowed USDT liability. For non-VIP accounts it is interest-free while the unrealised loss is within 30,000 USDT; otherwise the whole amount bears hourly interest (3.6% a year on 2026-11-27). Fees and funding paid without a USDT balance always bear interest. VERIFIED [5][6].
- VIP 0 fees: spot 0.10% maker and taker; perp 0.055% taker, 0.02% maker. VERIFIED [7].

## 2. Realised funding by year

% of notional received by a short per year; share of settlements negative in brackets. VERIFIED, computed [8][9].

| Year | Bybit BTC | Bybit ETH | Binance BTC | Binance ETH |
|---|---|---|---|---|
| 2020 | 18.4 (10%) a | 52.8 (0%) a | 17.2 (14%) | 27.4 (3%) |
| 2021 | 38.3 (9%) | 43.0 (3%) | 30.6 (7%) | 37.6 (4%) |
| 2022 | 3.0 (28%) | 2.0 (30%) | 4.2 (22%) | 0.8 (34%) |
| 2023 | 8.9 (9%) | 8.6 (12%) | 7.9 (10%) | 8.3 (9%) |
| 2024 | 12.0 (11%) | 12.5 (11%) | 11.9 (8%) | 13.0 (4%) |
| 2025 | 5.1 (18%) | 4.8 (22%) | 5.1 (13%) | 4.9 (16%) |
| 2026 to 27 Nov | 2.9 (27%) | 2.5 (29%) | 3.4 (24%) | 2.2 (29%) |
| Whole history | 12.6 (16%) | 13.7 (17%) | 11.4 (14%) | 13.5 (14%) |

a: partial year, annualised (from 25 Mar and 21 Oct 2020).

An independent table for Binance BTC (18.8, 35.9, 4.3, 8.2, 12.7, 5.3 for 2020-2025) equals my figures compounded. VERIFIED [10].

Worst stretches. VERIFIED, computed [8][9].

- ETH, September 2022: 29 straight negative settlements on Bybit cost 1.45%; worst 30 days -1.7% to -1.8%; worst 180 days -1.2%.
- BTC: worst 30 days -1.45% (Bybit) and -1.31% (Binance), both April 2020; November 2022 cost 0.88% on Bybit.
- 2026: the first two quarters paid 0-2% annualised with about 40% of settlements negative. Binance BTC's lowest 365-day total on record, 3.2%, ended 2026-10-11. No 365-day window was negative on any series (minimum 0.8%, Binance ETH, 2022).
- In 2026 no BTC or ETH settlement on either exchange exceeded 0.0100%, and 91-95% were below it. Bybit BTC settlements at exactly 0.0100% fell from 45% (2024) to 26% (2025) and 7% (2026).

## 3. Academic evidence

| Paper, sample | Result as stated | Costs included |
|---|---|---|
| He et al. [11]; Binance hourly, 2020-01-08 to 2024-03-11 | Gap-trading strategy, BTC: Sharpe 11.65 and 52.6% a year at zero cost; 3.35 and 13.0% at the high-fee tier (ETH 4.56, 18.8%). Funding part alone, BTC, zero cost: 19.6, 30.1, 4.1, 5.5, 18.2 for 2020-2024 | Maker fees: 0.0675% spot + 0.0144% futures one way (tier for 30-day volume above $1mn spot, $15mn perps). Exchange default assumed away |
| BIS WP 1087 [12]; dated futures, Mar 2019 - Jan 2022 | Carry about 10% a year; BTC 1-month mean 11.1% (OKEx), 8.7% (CME), range -25.7% to 55.4%. CME cash-and-carry: Sharpe 0.59, about 1% a month. Futures leg wiped out before expiry in 33% of months at 5x, 52% at 10x, 67% at 20x | None (before transaction costs and financing spreads) |
| Christin et al. [13]; Binance, 2020-08-11 to 2022-06-20 | USDT-contract carry: mean 21.8%, volatility 1.9%, Sharpe 11.5; sub-periods 39.0%, 19.6%, 14.7%, 7.6% | None (ignores margin, leverage, costs) |
| Borri et al. [14]; Binance BTC, 2020-08-01 to 2025-05-31 | Sharpe 6.45 full sample, 4.06 from 2024, negative in 2025; funding mean about 8% | Not stated |

All VERIFIED. INFERENCE: the highest tier in [11] is 0.164% per round trip against 0.31% for Bybit VIP 0 taker orders, and 37.6 of its 52.6 zero-cost BTC points came from trading the gap hourly, not from holding.

## 4. Compression

| Period | BTC funding, Bybit / Binance | sUSDe APY | 3-month T-bill |
|---|---|---|---|
| 2024 | 12.0 / 11.9 | 17.5 (from 16 Feb) | 4.97 |
| 2025 | 5.1 / 5.1 | 6.5 | 4.07 |
| 2026 to 27 Nov | 2.9 / 3.4 | 4.3 | 3.74 |
| Last 12 months | 2.9 / 3.5 | 4.3 | 3.73 |
| Last 6 months | 4.3 / 5.5 | 4.5 | 3.85 |

VERIFIED, computed [8][9][15][16]. ETH funding was 2.4% / 2.3% over 12 months and 3.3% / 3.6% over 6. The bill rate was 4.18% on 2026-11-24.

- sUSDe value locked peaked at $6.16bn (2025-09-23) and was $1.13bn on 2026-11-26. VERIFIED, computed [15]. Its yield includes lending, stablecoin and Treasury-type income, so it overstates pure funding. VERIFIED [17]. USDe value locked fell from $14.8bn in October 2025 to $7.6bn by 25 November as its 5.1% yield dropped below Aave's 5.4% USDC borrow cost. VERIFIED [18].
- CME BTC basis: 8.7% mean for Aug 2020 - Jan 2022 [12]; briefly negative in February 2025 [19]; about 5% in early April 2026, with CME open interest ($7.2bn) the lowest since February 2024 [20]; about 3% by August 2026 against 3.8% on two-year Treasuries [21]. The 3-month basis has paid less than the two-year Treasury since February 2026, the second such stretch after Aug 2022 - Jan 2023 [22]. VERIFIED.
- Conflicts: [20] uses a risk-free rate of about 4.5%; the 3-month bill averaged 3.6% that quarter [16]. [21] reports BTC funding near 8% at end-October 2026; my 30-day figures to 27 November are 5.3% (Bybit) and 6.4% (Binance).
- The Bybit BTC perp sat below its index in 99.8% of hours over the last 365 days (median -4.7 bp); the formula turns that into about 0.003% per 8 hours, 3.3% a year. VERIFIED, computed [23]. Reading this as arbitrage capital pricing funding down to the bill rate is INFERENCE.

## 5. Risks for a solo operator

- Counterparty. FTX filed on 2022-11-11 and repaid from February 2025 at November 2022 dollar prices (bitcoin $17,000 then, $96,000 at payout) [24]. Bybit lost about $1.5bn in February 2025, kept withdrawals open and rebuilt reserves in 72 hours with loans and deposits [25]. Bitget suspended withdrawals after a $387.5mn theft on 2026-09-24 [26]. Binance suspended withdrawals after a $6.3bn theft on 2026-10-29, reopened in phases and said it had replaced 95% of the assets by 2 November [27][28]. BlockFills halted withdrawals in February 2026 [29]. VERIFIED.
- ADL. On 2025-10-10 more than $19bn was liquidated and some well-hedged shorts were reduced or closed [30]. A newsletter lists delta-neutral trades whose short leg was ADL'd among the losers, without a source [31]. Binance paid $283mn to users liquidated while USDe (below $0.66 there), BNSOL or WBETH was their collateral [32]. Bybit closes ADL'd positions at the liquidated side's bankruptcy price [44]; its lower ADL priority for hedged accounts requires VIP 3 (assets of $500k or 30-day derivatives volume of $50mn) [33][7]. VERIFIED. I found no Bybit ADL count for that day.
- Basis. That evening the Bybit BTC perp closed a minute 84 bp below Bybit spot and its premium index touched -130 bp (ETH -163 bp). Intraday premiums ranged from -73 to +154 bp in 2021 and from -11 to +2 bp over the last 365 days. VERIFIED, computed [23].
- Short-leg margin. With spot in the same unified account a rally costs only the haircut on the spot gain. INFERENCE from [4][5]. A separately margined short that is never topped up would have been liquidated within 90 days of entry on 52% of days since September 2019 at 5x, 37% at 3x, 21% at 2x and 5% at 1x (ETH: 63%, 50%, 37%, 14%). VERIFIED, computed [34]; thresholds approximate.
- Four legs. Entry plus exit at VIP 0 costs 2 x 0.10% + 2 x 0.055% = 0.31% of notional with taker perp orders, 0.24% with maker fills. INFERENCE from [7].
- Tax (US sources; treatment depends on jurisdiction). "The U.S. federal tax treatment of funding payments is uncertain" (Cahill Gordon & Reindel [35]). A second analysis finds that neither the futures nor the swap regime fits a bitcoin perpetual cleanly and that there is no IRS guidance [36]. VERIFIED. I found no official non-US position.

## 6. Net return for a small account (INFERENCE)

Assumptions: VIP 0 fees [7]; 95% of capital in spot with an equal short in the same unified account, 5% in USDT; gross funding from section 2 (Bybit BTC); spread ignored (one tick is 0.02 bp); no ADL, borrow interest, tax or exchange loss. Net % of capital = 0.95 x (gross - 0.31% x round trips).

| Gross funding | Round trips a year | Net % of capital | $5k | $25k | $100k |
|---|---|---|---|---|---|
| 2.87% (last 12 months) | 1 | 0.95 x 2.56 = 2.43 | $122 | $608 | $2,432 |
| 2.87% | 4 | 0.95 x 1.63 = 1.55 | $77 | $387 | $1,549 |
| 5.12% (2025) | 1 | 0.95 x 4.81 = 4.57 | $228 | $1,142 | $4,570 |
| 5.12% | 4 | 0.95 x 3.88 = 3.69 | $184 | $922 | $3,686 |
| 8.67% (2023-2025 mean) | 1 | 0.95 x 8.36 = 7.94 | $397 | $1,986 | $7,942 |
| 8.67% | 4 | 0.95 x 7.43 = 7.06 | $353 | $1,765 | $7,059 |
| 3-month T-bill, 3.73% (last 12 months) | - | 3.73 | $187 | $933 | $3,730 |

## 7. Testability

- Funding history, free, no key: Bybit returns 200 records a call back to 2020-03-25 (BTCUSDT) and 2020-10-21 (ETHUSDT); Binance 1,000 a call back to 2019-09-10 and 2019-11-27. VERIFIED [8][9][37][38].
- Klines (1,000 a call on Bybit): Bybit spot from 2021-07-05; Bybit perp from 2020-03-25 (BTC) and 2021-03-15 (ETH); Bybit index and premium-index from 2020-03-25; Binance spot from 2017-08-17 and perp from 2019-09-08 (BTC), 2019-11-27 (ETH); Binance monthly funding files from 2020-01. VERIFIED [23][34][39][45].
- Both legs plus funding can therefore be replayed offline from September 2019 on Binance and from July 2021 on Bybit. INFERENCE. I found no free source for past ADL events, collateral ratios or borrow rates.
- Demo account: covers spot and derivatives in the unified account; starts with 50,000 USDT, 50,000 USDC, 1 BTC and 1 ETH; fills do not touch the real book [40]. The demo API has orders, wallet balance, collateral and margin-mode settings and the transaction log, and keeps orders 7 days [41]. VERIFIED.
- Funding in demo: Bybit says demo mirrors live funding rates [42], and the transaction log records funding as SETTLEMENT and deleveraging as ADL [43]. No page I opened states that funding is actually credited or debited on demo positions. UNVERIFIED.

## Not found or not opened

- K33, Kaiko, Coinglass and BitMEX research (the BitMEX report URLs redirected or returned 404). Section 2 rests on exchange data instead.
- The 2025 CEPR and Management Science versions of [12]; figures are from the March 2023 BIS version.
- The body of a 2026-03-11 Defiant article on Ethena's deployed basis capital (did not load).
- Bybit ADL counts for 2025-10-10; non-US tax guidance on funding.

Scripts and raw pulls:
/private/tmp/claude-501/-Users-artursibagatullin-KotlinProjects-MarketDump/cc21dcd0-8def-448b-a0be-9f407f2a525d/scratchpad/research/r2_scripts
/private/tmp/claude-501/-Users-artursibagatullin-KotlinProjects-MarketDump/cc21dcd0-8def-448b-a0be-9f407f2a525d/scratchpad/research/r2_data

## Sources

Dates are each page's own last-updated or publication date. API sources were pulled on 2026-11-27.

1. Bybit Help Center, Introduction to Funding Rate, updated 2026-11-24. https://www.bybit.com/en/help-center/article/Introduction-to-Funding-Rate
2. Bybit Help Center, Funding Fee Calculation, updated 2026-05-12. https://www.bybit.com/en/help-center/article/Funding-fee-Calculation
3. Bybit API, instruments-info for BTCUSDT and ETHUSDT (fundingInterval 480, upperFundingRate 0.00333). https://api.bybit.com/v5/market/instruments-info?category=linear&symbol=BTCUSDT
4. Bybit Help Center, Introduction to Bybit Unified Trading Account, updated 2026-01-13. https://www.bybit.com/en/help-center/article/Introduction-to-Bybit-Unified-Trading-Account ; Collateral Value Ratios, updated 2026-03-30. https://www.bybit.com/en/help-center/article/Assets-Collateral-Value-Ratio-List-UTA
5. Bybit API, tiered collateral ratio and margin data (BTC 0.98; ETH 0.98 to 2,700 ETH, 0.95 in the margin-data list; USDT hourly borrow rate 0.000004127). https://api.bybit.com/v5/spot-margin-trade/collateral?currency=BTC ; https://api.bybit.com/v5/spot-margin-trade/data
6. Bybit Help Center, Borrowing, Interest and Repayment (UTA), updated 2026-11-23. https://www.bybit.com/en/help-center/article/Borrowing-Repayment-UTA
7. Bybit Help Center, Trading Fee Structure, updated 2026-11-20. https://www.bybit.com/en/help-center/article/Trading-Fee-Structure
8. Bybit API, funding history (7,314 BTCUSDT and 6,685 ETHUSDT records). https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT
9. Binance API, funding rate history (7,906 BTCUSDT and 7,672 ETHUSDT records). https://fapi.binance.com/fapi/v1/fundingRate?symbol=BTCUSDT
10. Haghani and White, Elm Wealth, Perpetual Futures, 2026-08-04. https://elmwealth.com/perpetual-futures/
11. He, Manela, Ross, von Wachter, Fundamentals of Perpetual Futures, arXiv 2212.06888 v7, 2026-09-17 (Tables 3, 5, 7, 8). https://arxiv.org/html/2212.06888v7
12. Schmeling, Schrimpf, Todorov, Crypto carry, BIS Working Paper 1087, version of 2023-03-24 (Tables 1 and 5, Figure 5). https://www.bis.org/publ/work1087.pdf
13. Christin, Routledge, Soska, Zetlin-Jones, The Crypto Carry Trade, 2022-08-01 (Tables 3 and 4). https://www.andrew.cmu.edu/user/azj/files/CarryTrade.v1.0.pdf
14. Borri, Liu, Tsyvinski, Wu, Cryptocurrency as an Investable Asset Class: Coming of Age, arXiv 2510.14435 v4, 2026-03-21 (section 3.6). https://arxiv.org/html/2510.14435v4
15. DefiLlama yields API, Ethena sUSDe pool, daily APY and value locked from 2024-02-16. https://yields.llama.fi/chart/66985a81-9c51-46ca-9977-42b4fe7bc6df
16. FRED, 3-Month Treasury Bill Secondary Market Rate (DTB3, discount basis), to 2026-11-24. https://fred.stlouisfed.org/graph/fredgraph.csv?id=DTB3&cosd=2024-01-01&coed=2026-11-27
17. Ethena docs, Protocol Revenue, undated, read 2026-11-27. https://docs.ethena.fi/backing-assets/protocol-revenue
18. The Block, Yield compression triggers 50% TVL drop in USDe, 2025-11-25. https://www.theblock.co/amp/post/380210/yield-compression-triggers-50-tvl-drop-in-usde-despite-rising-onchain-usage
19. CME Group OpenMarkets, Spot ETFs Give Rise to Crypto Basis Trading, 2025-11-04. https://www.cmegroup.com/openmarkets/equity-index/2025/Spot-ETFs-Give-Rise-to-Crypto-Basis-Trading.html
20. The Block, CME Bitcoin futures activity slumps to 14-month low, 2026-04-09. https://www.theblock.co/news/business/2026-04-09-cme-bitcoin-futures-activity-slumps-to-14-month-low-as-basis-trade-unwind-drains-institutional-demand-396722
21. The Block, Sygnum sees bitcoin carry trades beating Treasury bills in 2027, 2026-11-19. https://theblock.co/news/markets/2026-11-19-sygnum-bitcoin-carry-trades-beating-treasury-bills-2027-443547
22. Glassnode, Paid to Wait (The Week Onchain, week 30), 2026-07-29. https://research.glassnode.com/the-week-onchain-week-30-2026/
23. Bybit API, premium-index, index and price klines. https://api.bybit.com/v5/market/premium-index-price-kline?category=linear&symbol=BTCUSDT&interval=60 ; https://api.bybit.com/v5/market/kline?category=spot&symbol=BTCUSDT&interval=D
24. Fortune, FTX bankruptcy repayments, 2025-02-19. https://fortune.com/crypto/2025/02/19/ftx-bankruptcy-repayments-sam-bankman-fried-crypto-fraction-john-ray/
25. CNBC via NBC10, Bybit says it fully replenished reserves after record $1.5 billion hack, 2025-02-24. https://www.nbcphiladelphia.com/news/business/money-report/crypto-exchange-bybit-says-it-fully-replenished-reserves-after-record-1-5-billion-hack/4117439/
26. Crypto Briefing, Bitget pauses withdrawals after $387.5M hack, 2026-09-25. https://cryptobriefing.com/bitget-pauses-withdrawals-351-million-hack/
27. Bloomberg via Insurance Journal, Suspected Billion-Dollar Binance Hack Sends Fear Through Crypto, 2026-10-30. https://www.insurancejournal.com/news/national/2026/10/30/890876.htm
28. Reuters via Khaleej Times, Binance sees outflows stabilising as exchange returns online, 2026-11-02. https://www.khaleejtimes.com/business/binance-sees-outflows-stabilising-as-exchange-returns-online-after-63-billionheist
29. The Block, BlockFills halts withdrawals, 2026-02-11. https://www.theblock.co/post/389443/cme-backed-crypto-lender-blockfills-halts-withdrawals-says-working-restore-liquidity
30. FTI Consulting, The Crypto Crash of October 2025: When Leverage Met Liquidity, 2025-12-24. https://www.fticonsulting.com/en/germany/insights/articles/crypto-crash-october-2025-leverage-met-liquidity
31. insights4vc, Inside the $19B Flash Crash, 2025-10-16. https://insights4vc.substack.com/p/inside-the-19b-flash-crash
32. The Block, Binance pays $283 million in compensation, 2025-10-12. https://www.theblock.co/news/markets/2025-10-12-binance-pays-283-million-in-compensation-following-fridays-depegs-covering-user-losses-374295
33. Bybit Help Center, Introduction to Delta Neutral Mode, updated 2026-06-11. https://www.bybit.com/en/help-center/article/Introduction-to-Delta-Neutral-Mode
34. Binance API, daily klines, futures and spot. https://fapi.binance.com/fapi/v1/klines?symbol=BTCUSDT&interval=1d ; https://api.binance.com/api/v3/klines?symbol=BTCUSDT&interval=1d
35. Kalbaugh and Schwartz (Cahill Gordon & Reindel), CLS Blue Sky Blog, 2026-06-15. https://clsbluesky.law.columbia.edu/2026/06/15/cahill-discusses-how-digital-asset-perpetual-contracts-came-onshore/
36. Diehl, Bloomberg Tax, Are Bitcoin Perpetuals Valid Futures Contracts for Tax Reporting?, 2026-09-11. https://news.bloombergtax.com/tax-management-memo/are-bitcoin-perpetuals-valid-futures-contracts-for-tax-reporting
37. Bybit API docs, Get Funding Rate History (limit 200), undated. https://bybit-exchange.github.io/docs/v5/market/history-fund-rate
38. Binance developer docs, Get Funding Rate History (limit 1000), undated. https://developers.binance.com/docs/derivatives/usds-margined-futures/market-data/rest-api/Get-Funding-Rate-History
39. Binance public data archive listing, monthly fundingRate files 2020-01 to 2026-10. https://s3-ap-northeast-1.amazonaws.com/data.binance.vision?delimiter=/&prefix=data/futures/um/monthly/fundingRate/BTCUSDT/
40. Bybit Help Center, Demo Trading FAQ, updated 2026-10-30. https://www.bybit.com/en/help-center/article/FAQ-Demo-Trading
41. Bybit API docs, Demo Trading Service, undated. https://bybit-exchange.github.io/docs/v5/demo
42. Bybit Learn, What Is Bybit Demo Trading?, undated. https://www.bybit.com/en/learn/bybit-guide/what-is-bybit-demo-trading
43. Bybit API docs, Get Transaction Log and its type enum, undated. https://bybit-exchange.github.io/docs/v5/account/transaction-log ; https://bybit-exchange.github.io/docs/v5/enum
44. Bybit Help Center, Auto-Deleveraging (ADL) Mechanism, updated 2026-04-13. https://www.bybit.com/en/help-center/article/Auto-Deleveraging-ADL
45. Bybit API docs, Get Kline (limit 1000), undated. https://bybit-exchange.github.io/docs/v5/market/kline
