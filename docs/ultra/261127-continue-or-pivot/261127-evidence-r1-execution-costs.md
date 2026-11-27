# R1 - Execution costs and maker-vs-taker economics

Research date 2026-11-27. VERIFIED = read in the source, or measured by me from a public endpoint; UNVERIFIED = snippet only; INFERENCE = my reasoning from verified facts. [n] = source list. Fees are in bps of notional.

## Headline

- Fees are about 94% of the execution drag: Bybit VIP 0 costs 11.0 bps per taker round trip against a half-spread of 0.01 to 0.03 bps.
- A maker leg saves 3.5 bps of fee; passive fills at the touch give back roughly 0.4 to 1.2 bps to adverse selection. No study found prices the missed fills of a multi-hour signal.
- Bybit Demo orders never enter the real order book, so demo cannot measure maker fills.
- Cheaper venues exist (taker round trip of 1 to 2 bps; zero maker fee), but none pays its lowest tier a rebate.
- Funding averaged 0.37 bps per 8 hours on BTC: about 2 bps for a 48-hour long.

## 1. Bybit fees, USDT perpetuals

| Tier | Qualifies with 30-day derivatives volume, or assets | Taker | Maker |
|---|---|---|---|
| VIP 0 | below VIP 1 | 5.50 | 2.00 |
| VIP 1 | >= $10M, or >= $100K | 4.00 | 1.80 |
| VIP 2 | >= $25M, or >= $250K | 3.75 | 1.60 |
| VIP 3 | >= $50M, or >= $500K | 3.50 | 1.40 |
| VIP 4 | >= $100M with API share <= 20%, or >= $1M | 3.20 | 1.20 |
| VIP 5 | >= $250M with API share <= 20%, or >= $2M | 3.20 | 1.00 |
| Supreme VIP | >= $500M with API share <= 20% | 3.00 | 0 |
| Pro 1 to Pro 6 (API share > 20%), BTC/ETH group | >= $100M up to >= $5,000M | 2.80 down to 1.50 | 1.00 down to 0 (Pro 5, Pro 6) |

- VERIFIED [1], updated 2026-11-20. Spot or options volume can also qualify; rates can differ by region. No VIP or Pro tier has a negative maker fee.
- Rebates exist only in the Market Maker Incentive Program (VERIFIED [2], updated 2026-10-21): application by email, one-month trial, monthly re-evaluation, orders at least 10x the contract minimum. BTCUSDT/ETHUSDT rebates: 0.10 bps at MM1 (weighted maker share >= 0.03% of 30-day contract maker volume), 0.25 at MM2 (>= 0.50%), 0.40 at MM3 (>= 1.00%); taker fee per Pro tier. Conflict: the fee page [1] says rebates reach 1 bp, the programme page shows at most 0.6 bps.
- INFERENCE: Bybit linear plus inverse turnover was about $10.3bn in 24 hours [3], so MM1 needs roughly $90M of maker volume per 30 days. The bot trades about $1M per 30 days (3.3 trades x 2 legs x $5,000 x 30), a tenth of the VIP 1 volume threshold.
- The 10% MNT fee discount on futures excludes API orders. VERIFIED [4], updated 2026-03-30.

## 2. Spread and tick size on Bybit

| Symbol | Price | Tick | Tick in bps | Quoted spread, 40 snapshots | $5k market order vs mid, median / worst |
|---|---|---|---|---|---|
| BTCUSDT | 61,520 | 0.10 | 0.016 | 1 tick in 40 of 40 | 0.008 / 0.66 bps |
| ETHUSDT | 1,722 | 0.01 | 0.058 | 1 tick in 40 of 40 | 0.029 / 0.57 bps |

- VERIFIED by measurement on Bybit's public endpoints, 13:03 to 13:06 UTC [3]. Limit: one calm 2.5-minute window; spreads widen in fast markets.
- INFERENCE: the half-spread is 0.15% to 0.5% of the 5.5 bps taker fee, so 11.0 of the project's 11.7 bps round trip is fee.
- VERIFIED [8]: in April 2023, of more than 3 million 1-USD market orders sent to Bybit's inverse BTC perpetual, 1.354% filled worse than the last book snapshot implied, mostly orders with positive short-term returns.

## 3. What a passive order really earns

| Study | Setting | Fill rate | Result |
|---|---|---|---|
| Albers et al. [5], arXiv 2025 | live, Binance BTCUSDT perpetual, Feb 2024, 232,897 minimum-size orders at the touch | 54.6%; about 30% to above 90% by book state | 1-second markout -0.06 to -0.56 bp at the front of the queue, -0.68 to -1.16 bp at the back; about -0.8 bp at 5 seconds; naive maker round trip -0.44 bp after a 0.5 bp rebate per leg |
| Gatto [6], working paper 2026 | simulated last-in-queue quoter at the touch, 2023-04 to 2026-05 | not reported | 10-second pre-fee markout: Bybit perpetuals -0.84 bp (95% interval -1.08 to -0.59), Binance -0.39, Hyperliquid -0.46 |
| DeLise [7], arXiv 2024 | model plus 10-year Treasury futures | n/a | post-fill drift -0.45 tick, close to the half tick a market order pays |
| Microstructure Lab [9], 2026-09-30 | simulation, 6,790 signals of 30 to 120 s, Binance Futures and Hyperliquid | 8% to 25% within 5 s | Binance: signals that would have filled returned -4.3 bps to a taker, the rest +4.9 bps |
| Hobby backtest [10], 2026-09 | 4-hour BTC bars, limit 0.05% / 0.10% / 0.50% below the close | 95.6% / 89.7% / 48.5% | missed trades beat filled ones by 0.9 to 1.4 percentage points; maker variant negative at 0.50% |

- All VERIFIED in the sources. Only [5] is a live experiment. [6], [9] and [10] use simulated fills and are not peer reviewed; [10] is weak evidence.
- Mechanism, VERIFIED [5]: given the next mid-price move, an order at the touch filled with probability 0 when the move was favourable and 1 when it was zero or adverse.
- Equities, VERIFIED from abstracts: Linnainmaa [11] attributes much of Finnish retail investors' poor post-trade returns to adverse selection of their limit orders. Lo, MacKinlay and Zhang [12] find fills inferred from price paths a very poor proxy for real limit-order fills.

INFERENCE for Bybit VIP 0:

- Nominal saving is 3.5 bps per maker leg. With a 1-tick spread a post-only order can only join the back of the queue (median displayed touch size about $98K [3]), so about 0.7 to 1.2 bps is given back per filled entry, leaving 2.3 to 2.8 bps.
- In a bracket only the entry and the take-profit can be maker; the stop stays taker. At the reported 37.9% win rate, fees fall from 11.0 to about 6.2 bps per trade (2.0 + 0.379 x 2.0 + 0.621 x 5.5): 4.8 bps nominal, about 4 bps after entry adverse selection, against the measured -14.4 bps.
- This assumes every entry fills. The evidence above says unfilled entries are disproportionately the winners; that cost is not quantified for multi-hour signals.

## 4. Bybit Demo Trading

- VERIFIED [13], updated 2026-10-30: demo simulates mainnet price movements and "executed orders don't enter the actual order book". Testnet orders do match, but in a separate book that does not follow mainnet prices.
- VERIFIED [14], 2023: demo orders are not visible in the order book; demo mirrors index and mark prices and funding rates.
- VERIFIED [15] [16]: demo is a reduced API: market data, orders, positions, wallet and transaction log, but no fee-rate endpoint and no WebSocket order entry. Public data comes from the mainnet stream, orders are kept 7 days, and demo data is cleared after 30 days without access [13].
- Not documented in any page I read: how a resting demo limit order is filled (touch or trade-through, queue position, partial fills), and which fee tier demo charges.
- INFERENCE: a demo order has no place in the real queue and no real counterparty, so demo cannot measure fill probability, queue position or adverse selection. It can test order handling. The live studies [5] [8] used minimum-size real orders; Bybit's BTCUSDT minimum is 0.001 BTC, about $61 [3].

## 5. Other venues, lowest tier, perpetuals

| Venue | Taker | Maker | Discounts and conditions | Taker round trip | Maker round trip |
|---|---|---|---|---|---|
| Bybit [1] | 5.5 | 2.0 | MNT -10%, not for API orders | 11.0 | 4.0 |
| Binance USDT-margined [17] | 5.0 | 2.0 | BNB -10% | 10.0 (9.0) | 4.0 (3.6) |
| Binance USDC/USD1-margined [17] | 4.0 | 0 | promotion; standard 5.0/2.0 shown struck through; BNB -10% | 8.0 (7.2) | 0 |
| OKX, regional page served [18] | 5.0 | 2.0 | maker 0 at VIP 6, rebates from VIP 7 | 10.0 | 4.0 |
| Bitget [19] | 6.0 | 2.0 | maker 0 at >= $1bn 30-day volume | 12.0 | 4.0 |
| MEXC BTCUSDT / ETHUSDT [20] | 1.0 / 2.0 | 0 | labelled Special Rate; MX -20% on eligible pairs; varies by region | 2.0 / 4.0 | 0 |
| Hyperliquid [21] | 4.5 | 1.5 | HYPE staking -5% to -40%; rebates need > 0.5% of maker volume | 9.0 | 3.0 |
| dYdX [22] | 5.0 | 1.0 | staking discounts; undated page also mentions a 50% trading rebate | 10.0 | 2.0 |
| Lighter, Standard account [23] | 0 | 0 | 300 ms delay on taker orders and cancels | 0 | 0 |
| Paradex, Retail orders [24] | 0 | 0 | API allowed with an interactive token; 300 ms delay; 1,000 orders per 24 hours | 0 | 0 |

- All rows VERIFIED on the venues' own pages, 2026-11-27. No lowest tier has a negative maker fee.
- Spreads, VERIFIED by my snapshots at 13:20 to 13:30 UTC [25]: Binance, OKX, Bitget and MEXC quoted the same median 1-tick spread as Bybit. Hyperliquid 0.16 bps (BTC) and 0.58 (ETH). Lighter about 0.7 bps, $5k costing 0.4 to 0.5 bps one way. Paradex retail book 1.7 to 2.0 bps, $5k costing 0.8 to 1.1 bps with spikes to 40 to 50 bps, on $2.1M of reported 24-hour BTC volume. dYdX 3.7 to 5.2 bps.
- Cheapest realistic round trip for $5k, INFERENCE: (a) taker: about 0.9 bps on Lighter, 2 bps on MEXC BTCUSDT (4 on ETHUSDT), 7.2 to 8.0 on Binance USDC-margined, 9 to 12 on the standard schedules. (b) maker: zero fees on Binance USDC-margined, MEXC, Lighter and Paradex retail; 2.0 on dYdX; 3.0 on Hyperliquid; 4.0 elsewhere. Adverse selection is extra.
- INFERENCE: the project's figures imply a gross result of about -2.7 bps per trade (-14.4 + 11.7), so zero costs alone would not make the measured result positive.

## 6. Funding for directional holders

| Period | BTCUSDT mean per 8h | ETHUSDT mean per 8h | Intervals positive (BTC / ETH) |
|---|---|---|---|
| 2025 | 0.47 | 0.44 | 82% / 78% |
| 2026 to 27 Nov | 0.26 | 0.23 | 73% / 71% |
| 2025-01-01 to 2026-11-27 | 0.37 (4.0% a year) | 0.34 (3.7% a year) | 78% / 75% |

- VERIFIED: computed from Bybit's public funding history, 2,087 eight-hourly settlements per symbol [3]. Binance gives 0.39 and 0.33 bps for the same span [26]. Bybit extremes: BTC -2.9 to +5.1 bps, ETH -11.8 to +3.4. The formula's fixed interest component is 1 bp per 8 hours [27]; the rate sat exactly there in 17% to 19% of intervals.
- Hold cost at a random entry hour, VERIFIED by computation on the same data: a BTC long paid on average 0.09 bps over 2 hours (75% of such holds cross no settlement), 1.1 over 24 hours and 2.2 over 48 hours (5th to 95th percentile -1.3 to +5.9). ETH: 0.09, 1.0, 2.0. Shorts receive what longs pay.

## Could not find or open

- How Bybit Demo fills resting limit orders, and its fee tier: not documented.
- Fill rate or missed-trade cost of post-only entries on a multi-hour BTC/ETH signal: no study found.
- Binance's promotion announcement, linked from its fee page, redirects to the announcements index, so the end date of the zero-maker promotion is unverified. OKX served its en-eu regional table, not the global one.
- SSRN blocked automated reading, so [6] was read through the repository README and the author's page. [8] was read through a rough PDF text extraction; only legible figures are cited.
- Retries after access was widened: Bybit Learn timed out again and was read by direct HTTP; the Binance announcement still returned no content; no API-documentation fetch had been refused.

## Sources

1. Bybit help centre, Trading Fee Structure, updated 2026-11-20. https://www.bybit.com/en/help-center/article/Trading-Fee-Structure
2. Bybit help centre, Introduction to the Market Maker Incentive Program, updated 2026-10-21. https://www.bybit.com/en/help-center/article/Introduction-to-the-Market-Maker-Incentive-Program
3. Bybit public market-data API, queried 2026-11-27 (instruments, tickers, order book, funding history; same calls for ETHUSDT). https://api.bybit.com/v5/market/instruments-info?category=linear&symbol=BTCUSDT ; https://api.bybit.com/v5/market/orderbook?category=linear&symbol=BTCUSDT&limit=200 ; https://api.bybit.com/v5/market/tickers?category=linear ; https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT&limit=200
4. Bybit help centre, FAQ - Paying Trading Fees with MNT, updated 2026-03-30. https://www.bybit.com/en/help-center/article/FAQ-Paying-Trading-Fees-with-MNT
5. Albers, Cucuringu, Howison, Shestopaloff, The Market Maker's Dilemma (first posted as To Make, or to Take, That Is the Question), arXiv 2502.18625, v1 2025-02-25, v2 2025-11-23. https://arxiv.org/html/2502.18625v2
6. Gatto, Quoting the Touch Does Not Pay Its Adverse Selection, SSRN working paper 7461901, 2026; repository last pushed 2026-09-25. https://github.com/DaruFinance/crypto-adverse-selection ; https://daru.finance/research/crypto-adverse-selection
7. DeLise, The Negative Drift of a Limit Order Fill, arXiv 2407.16527, 2024-07-23. https://arxiv.org/html/2407.16527v1
8. Albers, Cucuringu, Howison, Shestopaloff, The good, the bad, and latency: exploratory trading on Bybit and Binance, Quantitative Finance 25(6), 2025-06-24. https://ora.ox.ac.uk/objects/uuid:cdab1de2-7576-42e2-abae-ab12371eba76 ; PDF https://ora.ox.ac.uk/objects/uuid:cdab1de2-7576-42e2-abae-ab12371eba76/files/rs4655j600
9. The Microstructure Lab (Substack), Execution Simulation for HF Directional Alphas, 2026-09-30. https://themicrostructurelab.substack.com/p/execution-simulation-for-hf-directional
10. Hassnat07/crypto-ml-backtest, README, repository last pushed 2026-09-21. https://github.com/Hassnat07/crypto-ml-backtest
11. Linnainmaa, Do Limit Orders Alter Inferences about Investor Performance and Behavior?, Journal of Finance 65(4), 2010 (abstract). https://ideas.repec.org/a/bla/jfinan/v65y2010i4p1473-1506.html
12. Lo, MacKinlay, Zhang, Econometric Models of Limit-Order Executions, Journal of Financial Economics 65, 2002 (abstract). https://web.mit.edu/Alo/www/Papers/limit10.html
13. Bybit help centre, Demo Trading (including the FAQ tab), updated 2026-10-30. https://www.bybit.com/en/help-center/article/Demo-Trading
14. Bybit Learn, What Is Bybit Demo Trading, published 2023-06-08. https://www.bybit.com/en/learn/bybit-guide/what-is-bybit-demo-trading
15. Bybit API documentation, Demo Trading Service and FAQ, undated, read 2026-11-27. https://bybit-exchange.github.io/docs/v5/demo ; https://bybit-exchange.github.io/docs/faq
16. NautilusTrader documentation, Bybit integration, undated, read 2026-11-27. https://nautilustrader.io/docs/latest/integrations/bybit/
17. Binance, USDS-M Futures Trading Fee Rate, read 2026-11-27. https://www.binance.com/en/fee/futureFee
18. OKX, Trading fee, Futures tab (served as the en-eu regional page), read 2026-11-27. https://www.okx.com/fees
19. Bitget, Fee overview, Futures fee rates tab, read 2026-11-27. https://www.bitget.com/fee
20. MEXC, Fee overview, Futures tab (USDT-M), read 2026-11-27. https://www.mexc.com/fee
21. Hyperliquid documentation, Fees, undated, read 2026-11-27. https://hyperliquid.gitbook.io/hyperliquid-docs/trading/fees
22. dYdX documentation, Rewards, Fees and Parameters, undated, read 2026-11-27. https://docs.dydx.xyz/concepts/trading/rewards
23. Lighter documentation, Trading Fees, undated, read 2026-11-27. https://docs.lighter.xyz/trading/trading-fees
24. Paradex documentation, Trading Fees and Trader Profiles, undated, read 2026-11-27. https://docs.paradex.trade/trading/trading-fees ; https://docs.paradex.trade/trading/trader-profiles
25. Public order-book endpoints, sampled 2026-11-27. https://fapi.binance.com/fapi/v1/depth?symbol=BTCUSDT ; https://www.okx.com/api/v5/market/books?instId=BTC-USDT-SWAP ; https://api.bitget.com/api/v2/mix/market/merge-depth?productType=USDT-FUTURES&symbol=BTCUSDT ; https://contract.mexc.com/api/v1/contract/depth/BTC_USDT ; https://api.hyperliquid.xyz/info (l2Book) ; https://indexer.dydx.trade/v4/orderbooks/perpetualMarket/BTC-USD ; https://api.prod.paradex.trade/v1/orderbook/BTC-USD-PERP/interactive ; https://api.prod.paradex.trade/v1/markets/summary?market=BTC-USD-PERP ; https://mainnet.zklighter.elliot.ai/api/v1/orderBookOrders?market_id=1
26. Binance public funding history, queried 2026-11-27. https://fapi.binance.com/fapi/v1/fundingRate?symbol=BTCUSDT
27. Bybit help centre, Introduction to Funding Rate, updated 2026-11-24. https://www.bybit.com/en/help-center/article/Introduction-to-Funding-Rate
