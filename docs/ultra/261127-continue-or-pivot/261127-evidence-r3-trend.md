# R3: Published evidence on systematic directional crypto strategies and on breadth

Research date 2026-11-27. Tags as defined in the brief. Numbers in [ ] point to the source list.

## Summary of the evidence

Published support for trend following on BTC and ETH sits at signal horizons of days to weeks. I found no verified result showing a 2-4 hour trend rule on BTC or ETH surviving a 10+ bps round trip. Backtests net of 10 bps report Sharpe near 1.5 through March 2025; live results since the start of 2025 are mostly negative (one data provider disagrees), with 12 to 22+ months under water. Large caps correlate 0.6-0.9, so 20 coins give about 1.6 independent directional bets against 1.1-1.25 for two. (INFERENCE.)

## 1. Time-series momentum on BTC and ETH

| Source | Sample; costs | Result | Tag |
|---|---|---|---|
| Liu, Tsyvinski [1] | BTC 2011-01 to 2018-05, ETH from 2015-08; daily and weekly; no costs | A 1 s.d. higher BTC weekly return adds 3.16% next week; effect lasts 1-4 weeks. ETH: positive at 1 day only | VERIFIED (working paper) |
| Detzel et al. [2] | Daily BTC; sample and costs not in abstract | Price-to-moving-average ratios predict returns in and out of sample | VERIFIED, abstract only |
| Hudson, Urquhart [3] | Daily, about 15,000 rules, to 2017-12; out of sample 2018-01 to 2018-06; break-even costs reported | Best in-sample rules lost money on Bitcoin out of sample; positive on LTC, XRP, ETH | VERIFIED |
| Rozario et al. [4] | BTCUSD hourly, 2011-09 to 2019-12, walk-forward; costs assumed negligible | Moving averages near 10 and 40 days work, slightly less so recently; "notable absence of profitable intra-day trend following strategies" | VERIFIED |
| Grayscale [5] | BTC daily, 2012-01 to 2023-07, long or cash; costs not stated | Sharpe 1.9 (50-day MA) and 1.7 (20/100-day crossover) vs 1.3 buy-and-hold; lower total return than buy-and-hold in 2020-2023 | VERIFIED |
| Quantpedia [6] | BTC daily, 2015-11 to 2024-08, out of sample from 2022-02; costs not mentioned | Buying 10-50-day highs kept working out of sample, slightly weaker than before | VERIFIED |
| Zarattini et al. [7] | Daily, 2015-01 to 2025-03; Donchian 5-360 days, 25% vol target; 10 bps | Long-only: BTC Sharpe 1.56, max drawdown 19%; ETH 1.51, 15%. BTC long-short 1.31 gross. Lookbacks up to 60 days: win rates 34-49%, gain:loss 2.8-9.2 | VERIFIED |
| Gbadebo [8] | 8 majors, daily, 2020-01 to 2025-10, long-short EMA; no costs | 31.96% a year, max drawdown 45.5%, Sharpe about 0.5 (my annualization of daily 0.028); losses in 2022-2023, modest gains in 2024-2025 | VERIFIED |
| Shen et al. [9] | BTC intraday; sample and costs not in abstract | First half-hour return predicts the last half-hour | VERIFIED, abstract only |

- INFERENCE: the short-lookback rules in [7] win 34-49% of trades and rely on winners 3-9 times the size of losers, with trailing exits. At a fixed reward:risk of 1.6 the zero-edge win rate is 38.5%; over 190 trades its standard error is 3.5 points, so 37.9% cannot be told apart from zero edge or from a small positive one.

## 2. Hours-horizon rules after fees; decay

- VERIFIED: no profitable intraday trend rule on BTC spot even at zero cost [4]. A 2026 review of 23 studies finds predictability at the daily horizon, not hourly or monthly, and doubts it survives costs [10].
- VERIFIED: costs bite hardest at short horizons: the 5-day BTC model's CAGR falls from 34% to 18% at 50 bps [7].
- VERIFIED: two results survive 10+ bps; neither is trend on majors alone. A 120-minute cross-sectional reversal model on 40 coins earned 7.1 bps a day after 15 bps per half-turn (3 months out of sample, 2018) [11]. A non-peer-reviewed 6-hour-bar trend system on 150+ Binance perps reports 2022-2024 out-of-sample Sharpe 2.41 at 4 bps per fill, 1.62 at 12 bps, 2.08 on 4-hour bars, 1.54 on 1-hour bars and -0.31 in bear regimes; it re-optimises monthly and dates its test period inconsistently [12].
- VERIFIED: a BTC intraday trend ensemble shows gross Sharpe about 1.6 for 2018-2025, stronger after mid-2020 and concentrated around the Monday Asia open; no net figure [13].
- Decay, for. VERIFIED: top-30 momentum earned 1.74% a week from 2016-01 to 2020-07 and was negative afterwards (no costs) [14]; a 2014-2023 study reports that every momentum strategy it tested failed in 2022-2023 (abstract only) [15]; also [3], [8].
- Decay, against. VERIFIED: the two-week momentum quintile spread across all coins above $1M is 2.6% a week for 2014-2025 and 2.1% after 2020 (costs not stated) [16]; also [6], [13].

## 3. Live trend following, 2022-2026

| Record | 2022 | 2023 | 2024 | 2025 | 2026 YTD |
|---|---|---|---|---|---|
| VisionTrack Quantitative index (directional quant funds, net of fees, equal-weighted) [17] | -26.62% | +55.87% | +60.82% | -9.95% | -8.77% (Oct) |
| Bitcoin, same table [17] | -64.23% | +155.90% | +121.09% | -6.40% | -11.46% |

Both VERIFIED; 2025-2026 figures include estimates.

- VERIFIED: Global X Bitcoin Trend Strategy ETF (four-EMA signal, 0-100% bitcoin futures; launched 2024-03-20) returned +4.81% in 2025 and 5.41% a year to end-2025 [18]; it was liquidated in October 2026 [19]. INFERENCE: Bitcoin returned about 15% a year over that window [20].
- VERIFIED: Bitwise BITC (10/20-day EMA, long or flat, since 2024-12-03): NAV -12.28% in the year to 2026-09-30; all Treasury bills and cash on 2026-11-25 [21]. INFERENCE: Bitcoin fell about 27% over that year [20].
- VERIFIED, conflicting: Crypto Insights Group data put directional funds at -2.5% for January-November 2025 [22] but quant directional funds at +30.2% cumulative for 2025-01 to 2026-08 [23]. VisionTrack shows the opposite sign; constituents differ.
- UNVERIFIED: Bloomberg (2026-02-27) reportedly says choppy 2025 markets punished crypto trend funds and XBTO's trend fund gained 13.3% in January 2026 after turning short (CAPTCHA; not opened).
- Time under water. INFERENCE: the VisionTrack quant index was 17.9% below its end-2024 level 22 months later. VERIFIED: [8] shows two consecutive losing years; the SG Trend Index of diversified CTAs fell 20.4% from 2024-05 to 2025-05, has had 16 drawdowns above 10% since 2000 [24], and its -18.6% for the 12 months to 2025-04 was its worst [25].
- INFERENCE: a system with a true Sharpe of 1.5 loses money in about 27% of two-month windows; at 1.0, 34%.

## 4. Breadth

- VERIFIED: correlation. Average pairwise about 0.6 over the last decade [26]; one-year correlations with BTC 0.70-0.82 [27]; 90 days to 2026-09-20: ETH 0.89, XRP 0.87, SOL 0.81, BNB 0.72 [28].
- INFERENCE: effective independent bets = N / (1 + (N-1) x rho). At rho 0.6: 1.25 for 2 coins, 1.61 for 20, 1.64 for 50. BTC plus ETH at 0.85: 1.08. Going from 2 to 20 coins lifts a directional Sharpe about 1.2 times at most.
- VERIFIED: backtests agree. Trend Sharpe with 5, 20 and 50 assets: 1.44, 1.57, 1.54 long-only; 1.09, 1.24, 1.19 long-short; highest at about two assets [7]. Man AHL puts the optimum at 10-15 coins, after which costs and liquidity dominate [26].
- VERIFIED: cross-sectional momentum. About 3% a week in 2014-2018 across 1,707 coins (4.2% above median size, 0.6% below), before costs and shorting limits [29]. A machine-learned trend factor earned 1.90-2.45% a week net of 30-60 bps among the largest 100 coins, at 68% weekly turnover, 2015-04 to 2022-05 [30]. Top 30 coins, 2016-2023: an insignificant 0.90% a week [14]. Eight majors: 14.59% a year, 55% drawdown, gross [8].
- VERIFIED: costs. Bybit non-VIP perp fees: 0.055% taker, 0.02% maker on standard contracts; 0.11% taker in the Innovation Zone [31]. Top-of-book spreads on Bybit USDT perps, 2026-11-27 13:19 UTC [32]: 0.02 bps BTC, 0.06 ETH, 1.4 SOL, 6.6 ADA; medians 1.7 bps for 24-hour-turnover ranks 3-20, 2.1 for 21-50, 2.7 for 51-100. Turnover: $3.7bn BTC, $56M at rank 20, $16M at rank 50. A single snapshot; ranks include tokenised-stock contracts.

## 5. Other families (not trend)

- Short-term reversal. For: [11]. Against: across 3,600+ coins daily reversal comes from illiquid coins, while the largest show daily momentum (abstract only) [33]; buying BTC at 10-50-day lows gave low or negative returns from 2022-02 to 2024-08 [6]; altcoin mean-reversion funds were hit hardest in the 2025-10-10 crash [22]. VERIFIED.
- Volatility-managed momentum. For: scaling top-30 momentum by past volatility gave 1.86-2.40% a week [14]. Against, same paper: tail risk unchanged, one coin's crash erased plain momentum, no costs. VERIFIED.
- Attention, sentiment, on-chain. For: Google-search attention predicts BTC returns 1-2 weeks ahead (to 2018, no costs) [1]. Against: stock-to-flow and Metcalfe fit in sample only, and sentiment and technical measures predict poorly out of sample, though a blend timed BTC well (abstract only) [34]; on-chain relations are spurious or regime-specific [10]. VERIFIED.
- Carry and market-neutral. For: VisionTrack Market Neutral +11.70% in 2025, +4.62% in 2026 to October, -2.20% in 2022 [17]. Against: carry Sharpe fell from 6.45 (2020-08 to 2025-05) to negative in 2025 [16]; low funding left basis trades without meaningful returns in 2026 [23]. VERIFIED.

## Not found or not opened

- Han, Kang, Ryu (SSRN 4675565): SSRN and a university copy returned 403 twice. UNVERIFIED snippet: with costs and liquidation modelled, time-series momentum is strong, cross-sectional weak, and profit falls most at short holding periods.
- Huang, Sangiorgi, Urquhart (SSRN 4825389): not opened; known only from a citation in [8].
- Full texts of [2] and [9] (publisher bot check) and journal versions of [1] and [29] (working papers read). The Sharpe gains in [2] and cost treatment in [9] are unconfirmed.
- A trend-only crypto index with a public multi-year record, and time under water in months for any live crypto trend program.
- Altcoin perp spreads in stressed markets; only the snapshot in [32].
- Process: after access was widened I retried each refused primary source once. SSRN, the university copy, Bloomberg and Wiley stayed blocked (403, CAPTCHA or bot check, which I did not bypass); the Global X fund page is gone, so I used its SEC prospectus [18]. MDPI, Monash, Grayscale, Man, CME, Springer and Bybit opened in the browser pane. One attempt to open the university PDF there raised a save-file dialog on the user's screen; I did not retry it.

## Sources

All opened on 2026-11-27.

1. Liu, Tsyvinski, "Risks and Returns of Cryptocurrency", NBER WP 24877, 2018-08 (Review of Financial Studies 34(6), 2021). https://www.nber.org/system/files/working_papers/w24877/w24877.pdf ; journal abstract https://ideas.repec.org/a/oup/rfinst/v34y2021i6p2689-2727..html
2. Detzel, Liu, Strauss, Zhou, Zhu, "Learning and predictability via technical analysis", Financial Management 50(1), 2021-03. Abstract only. https://ideas.repec.org/a/bla/finmgt/v50y2021i1p107-137.html
3. Hudson, Urquhart, "Technical trading and cryptocurrencies", Annals of Operations Research 297, online 2019-08-30. https://link.springer.com/article/10.1007/s10479-019-03357-1
4. Rozario, Holt, West, Ng, "A Decade of Evidence of Trend Following Investing in Cryptocurrencies", arXiv 2009.12155, 2020-09. https://ar5iv.labs.arxiv.org/html/2009.12155
5. Pandl, Zhao (Grayscale Research), "The Trend is Your Friend", 2023-08-09. https://research.grayscale.com/reports/the-trend-is-your-friend-managing-bitcoins-volatility-with-momentum-signals
6. Beluska (Quantpedia), "Revisiting Trend-following and Mean-reversion Strategies in Bitcoin", 2024-09-12. https://quantpedia.com/revisiting-trend-following-and-mean-reversion-strategies-in-bitcoin/
7. Zarattini, Pagani, Barbon, "Catching Crypto Trends", version 2025-04-09 (Swiss Finance Institute Research Paper 25-80). https://concretumgroup.com/wp-content/uploads/2026/02/Catching-Crypto-Trends.pdf
8. Gbadebo, "Momentum Trading in Cryptocurrencies: A Comparative Study of Time-Series and Cross-Sectional Strategies", Buhalterines apskaitos teorija ir praktika 33, accepted 2026-04-30. https://www.journals.vu.lt/BATP/en/article/download/44540/42590/138419
9. Shen, Urquhart, Wang, "Bitcoin intraday time series momentum", Financial Review 57(2), 2022-05. Abstract only. https://research.birmingham.ac.uk/en/publications/bitcoin-intraday-time-series-momentum/
10. Baquero, "Bitcoin Price Prediction: Peer-Reviewed Evidence and Social Media Discourse", arXiv 2606.00071, 2026-05-20. https://arxiv.org/html/2606.00071
11. Fischer, Krauss, Deinert, "Statistical Arbitrage in Cryptocurrency Markets", Journal of Risk and Financial Management 12(1), 2019-02-13. https://www.mdpi.com/1911-8074/12/1/31
12. Bui, Nguyen, "Systematic Trend-Following with Adaptive Portfolio Construction", arXiv 2602.11708, 2026-02-12. Not peer reviewed. https://arxiv.org/html/2602.11708v1
13. Pagani (Concretum Group), "Seasonality in Bitcoin Intraday Trend Trading", 2026 (page shows no date). https://concretumgroup.com/seasonality-in-bitcoin-intraday-trend-trading/
14. Grobys, Kolari, Sandretto, Shahzad, Aijo, "Cryptocurrency momentum has (not) its moments", Financial Markets and Portfolio Management 39, 2025-03-27. https://link.springer.com/article/10.1007/s11408-025-00474-9
15. Zhao, Guo, Zhang, "The Efficiency of Momentum Factors in Cryptocurrency", ICPCSEE 2025 proceedings, 2025-11-10. Abstract only. https://link.springer.com/chapter/10.1007/978-981-95-2566-9_30
16. Borri, Liu, Tsyvinski, Wu, "Cryptocurrency as an Investable Asset Class: Coming of Age", arXiv 2510.14435v3, 2026-02-06. https://arxiv.org/html/2510.14435v3
17. Galaxy VisionTrack Crypto Hedge Fund Indices, as of 2026-10. https://visiontrack.galaxy.com/indices ; methodology https://visiontrack.galaxy.com/methodology
18. Global X Bitcoin Trend Strategy ETF, summary prospectus, 2026-03-01 (SEC). https://www.sec.gov/Archives/edgar/data/1432353/000143235326000251/a497kbitcointrendstrategy.htm
19. Global X, "Global X Announces Fund Liquidations", 2026-09-16. https://markets.financialcontent.com/spoke/article/bizwire-2026-9-16-global-x-announces-fund-liquidations ; fund status https://stockanalysis.com/etf/btrn/
20. Coinbase public price API, BTC-USD reference price at 00:00 UTC: 2024-03-21 67,859; 2025-10-01 114,068; 2026-01-01 87,498; 2026-10-01 83,556. https://api.coinbase.com/v2/prices/BTC-USD/spot?date=2024-03-21 (same path for the other dates)
21. Bitwise, BITC fund page, performance as of 2026-09-30, holdings 2026-11-25. https://www.bitwiseetfs.com/systematic-active/bitc ; strategy announcement 2024-12-03 https://bitwiseinvestments.com/newsroom/bitwise-debuts-momentum-based-trendwise-strategies-in-three-crypto-futures-etfs
22. Bloomberg, "Crypto Chaos Jolts Hedge Funds in Worst Year Since 2022 Crash", 2025-12-19, read in the InvestmentNews republication. https://www.investmentnews.com/alternatives/crypto-chaos-jolts-hedge-funds-in-worst-year-since-2022-crash/263643
23. The Block, "The Funding: What has changed for crypto hedge funds since last October's crash?", 2026-10-06. https://www.theblock.co/newsletters/the-funding/2026-10-06-crypto-hedge-funds-performance-417863
24. Cambridge Associates, "Does Trend-Following's Recent Struggle Signal That the Strategy Is Structurally Broken?", 2025-08-19. https://www.cambridgeassociates.com/insight/does-trend-followings-recent-struggle-signal-that-the-strategy-is-structurally-broken/
25. Man Group, "Trend Following and Drawdowns: Is This Time Different?", 2025-06-17. https://www.man.com/insights/is-this-time-different
26. Rzym, Abou Zeid (Man Group), "In Crypto We Trend", 2024-12-19. https://www.man.com/insights/in-crypto-we-trend
27. Norland (CME Group), "Can Crypto World Break Free From Bitcoin's Undertow?", 2026-02-11. https://www.cmegroup.com/insights/economic-research/2026/can-crypto-world-break-free-from-bitcoins-undertow.html
28. cryptoticker.io via CoinStats, "Correlation in a Crypto Portfolio: Why Ten Coins Are Not Diversification", 2026-09-22. https://coinstats.app/news/45a8b027855740a90c13d5e9f2b399f22953d7571bf6553e4c5b104b8bb23108_Correlation-in-a-Crypto-Portfolio-Why-Ten-Coins-Are-Not-Diversification
29. Liu, Tsyvinski, Wu, "Common Risk Factors in Cryptocurrency", NBER WP 25882, 2019-05 (Journal of Finance, 2022). https://www.nber.org/papers/w25882.pdf
30. Fieberg, Liedtke, Poddig, Walker, Zaremba, "A Trend Factor for the Cross-Section of Cryptocurrency Returns", Journal of Financial and Quantitative Analysis 60(7), online 2025-07-15. https://www.cambridge.org/core/services/aop-cambridge-core/content/view/S0022109024000747
31. Bybit, "Bybit Trading Fee Structure", updated 2026-11-20. https://www.bybit.com/en/help-center/article/Trading-Fee-Structure
32. Bybit public market-data API, all linear tickers, snapshot 2026-11-27 13:19 UTC (846 USDT contracts; spreads and medians computed by me). https://api.bybit.com/v5/market/tickers?category=linear
33. Zaremba, Bilgin, Long, Mercik, Szczygielski, "Up or down? Short-term reversal, momentum, and liquidity effects in cryptocurrency markets", International Review of Financial Analysis 78, 2021. Abstract only. https://ideas.repec.org/a/eee/finana/v78y2021ics1057521921002349.html
34. Shelton, "Bitcoin Return Prediction: Is It Possible via Stock-to-Flow, Metcalfe's Law, Technical Analysis, or Market Sentiment?", Journal of Risk and Financial Management 17(10), 2024-10. Abstract only. https://ideas.repec.org/a/gam/jjrfmx/v17y2024i10p443-d1490211.html

## Addendum: rule specification of [7]

Printed page numbers (PDF page = printed + 1); prose paraphrased.

1. Ensemble. VERIFIED (S4.3, p.10): lookbacks 5, 10, 20, 30, 60, 90, 150, 250, 360 days. Combo weight = simple average of the nine model weights; return(t) = w_combo(t-1) x asset return(t).
2. Entry. VERIFIED (S4.1, p.7; S4.3, p.10): channels use daily closes: Up_n(t) = max(Close(t) ... Close(t-n+1)), Down_n(t) = min of the same, Mid_n = 0.5 x (Up_n + Down_n). Long when Close(t) = Up_n(t). No intraday breakout; fills implied at the signal close. NOT STATED IN PAPER: execution lag, slippage, close timestamp.
3. Exit. VERIFIED (S4.1, p.7, footnote 3): stop starts at Mid_n on entry; Stop(t+1) = max(Stop(t), Mid_n(t)); flat when Close(t) <= Stop(t). No profit target or other stop.
4. Sizing. VERIFIED (S4.2, pp.8-9; S5.1, pp.14-15): w_n(t) = min(25% / sigma(t), 200%) x Pos_n(t); sigma = 90-day annualized volatility of daily returns; resized daily. After S5.1, volatility-driven resizing only when current and target allocation differ by more than 20%; signal trades execute immediately. NOT STATED IN PAPER: annualization factor; whether 20% is relative or absolute.
5. Data and costs. VERIFIED (S3, p.5; S5.1, pp.13-15): CoinMarketCap daily OHLCV aggregated across exchanges (spot composite). 10 bps used after S5.1. NOT STATED IN PAPER: per side or round trip; funding, financing or borrow costs; risk-free rate.
6. Results. VERIFIED: BTC gross (Table 1, p.12), 2015-01-01 to 2025-03-19: CAGR 30%, volatility 17%, Sharpe 1.58, max drawdown 19%. Net of 10 bps (Table 3, p.17): BTC from 2015-01: 30%, 17%, 1.56, 19%; ETH from 2015-08: 27%, 16%, 1.51, 15%. Tables 1 and 3 disagree on BTC Sortino (2.03 vs 1.23) and MAR (0.88 vs 1.15). NOT STATED IN PAPER: per-year or sub-period results.
7. Portfolio. VERIFIED (S7.1-7.2, pp.16-19): each month-end, coins listed 365+ days, excluding wrapped tokens, stablecoins and NFT collectibles, with 30-day median daily volume of $2M+; ranked by that volume, top B kept (5-50 tested, headline 20); 1/B of capital each, Combo run per coin, monthly rebalance. Dropped if that median falls below $1M or median daily price change is under 0.5%.

## Addendum 2: Table 3 and portfolio facts for [7]

Printed page numbers.

(a) VERIFIED (Table 3, p.17; S6, pp.15-16): yes, 40 coins, the top 40 by cumulative trading volume since inception; long-only Combo, net of 10 bps. Sharpe range 0.21 (BSV) to 1.68 (SOL); 16 of 40 at or above 1.0, 8 below 0.5. NOT IN PAPER (my calculation): median 0.805, mean 0.88; BTC ranks 2nd, ETH ties for 3rd with FTM.
(b) VERIFIED (S6, p.16): the authors concede that "this study is affected by selection bias", because it covers only the most liquid, best-known coins. The dataset is described as survivorship-bias-free (S3, p.5); the Section 7 portfolio picks coins monthly from trailing 30-day volume (S7.1, p.18).
(c) VERIFIED (S7.2 and Figure 4, pp.19-20), paraphrased: Sharpe peaks with as few as two assets, but the authors call such concentrated portfolios undesirable in practice: optimal only in hindsight, with high idiosyncratic risk. Sharpe stabilizes beyond 20 assets; they suggest roughly 10-20 coins.
(d) VERIFIED (Table 4, p.19): top 20, long-only, net of 10 bps, 2015-01-01 to 2025-03-19: CAGR 18%, volatility 9%, Sharpe 1.57, max drawdown 11%. Fewer than 20 coins qualified before mid-2017 (p.22).
