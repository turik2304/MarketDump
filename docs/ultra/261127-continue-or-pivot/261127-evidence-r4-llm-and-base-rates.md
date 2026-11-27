# R4: LLM-driven trading, retail base rates, backtest haircuts

Research date 2026-11-27. V = VERIFIED (read in the opened source), U = UNVERIFIED (secondary source or snippet only), I = INFERENCE (my arithmetic or reasoning). [n] = source list. PDFs [43][44][46][48][52][53][54][55] were read as extracted text, alphaarena.ai in a browser, other pages through an automated page reader.

In the live-money arenas and the live crypto tests I opened, most LLM trading agents lost money or trailed buy-and-hold; equity benchmarks without costs are mixed. Cross-vendor agreement is the documented norm. Reported loss rates in leveraged retail products run from about two-thirds to 97% of accounts. The backtest literature documents a t-hurdle of 3 and an out-of-sample decay of 26-73%.

## 1. Live and out-of-sample evidence on LLM trading agents

### Alpha Arena (Nof1)

Season 1 design (V [1]): six models, $10,000 each, Hyperliquid perpetuals on six coins including BTC and ETH, one shared prompt, numeric inputs only, no news, a decision every 2-3 minutes. Nof1 wrote in advance that "early successes may be the result of luck" [1]. It listed small samples and a short window as flaws and said fees dominated PnL in development runs.

Season 1 results (17 or 18 Oct to 3 Nov 2025 [3][57]). Nof1's site no longer shows them (V [7]). Secondary sources conflict on the four losers (all rows U):

| Model | Final equity [3][4] | Recomputed from chain data [6] | Fees; fills [6] |
|---|---|---|---|
| Qwen3 Max | $12,231 (+22.3%) | +20.3% | $1,669; 456 |
| DeepSeek V3.1 | $10,489 (+4.9%) | +6.9% | $719; 341 |
| Claude Sonnet 4.5 | $5,799 (-42.0%) | -29.9% | $590; 320 |
| Gemini 2.5 Pro | $5,445 (-45.6%) | -57.7% | $1,347; 1,286 |
| Grok 4 | $4,208 (-57.9%) | -45.1% | $391; 346 |
| GPT-5 | $4,126 (-58.7%) | -63.4% | $545; 684 |

Press returns in [5] sit within 2 points of the recomputation. Either way 2 of 6 were profitable, the six accounts together lost 28-30%, and fees were $5,261, or 8.8% of the $60,000 staked (I).

Season 1.5 (US equity perpetuals, eight models x four rule sets, $10,000 per account, ended 3 Dec 2025). The banner credits the winner with 12.11% and $4,844 in two weeks (V [2]). Leaderboard as displayed on 2026-11-27 (rows V [7]; per-model sums I):

| Model (4 accounts) | Return | Fees | Completed trades |
|---|---|---|---|
| Grok 4.20 | +10.2% | $2,287 | 776 |
| GPT-5.1 | -12.1% | $4,681 | 2,387 |
| Qwen3-Max | -37.6% | $8,131 | 3,855 |
| Kimi K2 Thinking | -40.2% | $8,892 | 2,171 |
| DeepSeek V3.1 | -42.2% | $8,734 | 3,049 |
| Gemini 3 Pro | -45.1% | $6,300 | 3,382 |
| Claude Sonnet 4.5 | -50.9% | $7,080 | 2,282 |
| Grok 4 | -63.6% | $6,785 | 2,310 |

6 of 32 accounts ended above $10,000. Total equity: $207,420 of $320,000 (-35.2%). Fees: $52,889, or 16.5% of capital and 47% of the net loss. Win rates: 26.3-40.6%. Within one rule set Grok 4.20 made 158 trades and Qwen 1,418. The table shows Grok 4.20 at 10.2%, not 12.11%; chat entries dated 6 Dec suggest post-close activity (I [2]). Bloomberg reported the same 6 of 32 and a loss of about a third (V in translation [8]).

No later season is public: the site still shows Season 1.5 as ended and one blog post, from 2025-10-27 (V [2]). Bloomberg said in May 2026 that Season 2 was in preparation (V [8][9]). A blog it cited tracked 11 public AI trading arenas; two had a profitable median model (U [8][10]).

### Academic evaluations

| Study | Design | Result (all V) |
|---|---|---|
| FINSABER [11] | 2004-2024, 100+ US stocks | Buy-and-hold Sharpe 0.32-0.70; the two LLM agents -0.29 to 0.24 |
| Profit Mirage [12], Memorization [13] | Before vs after model cutoff | Agent Sharpe decay 51-62%. S&P 500 direction recall: 80.6% before cutoff, 45.7% after |
| StockBench [14] | 82 post-cutoff days, no costs | Returns -2.8% to +2.5% vs +0.4% buy-and-hold; 8 of 13 beat it, though the abstract says most do not |
| LiveTradeBench [15] | Live 50 days, 21 LLMs, no costs | Polymarket: 4 of 21 positive, worst -57.6%. Chat-leaderboard score vs return: correlation 0.054 and -0.38 |
| AI-Trader [16] | Live crypto, 1-14 Nov 2025 | All six models lost 12.2-18.6%; index -14.3% |
| Agent Market Arena [17] | Live Aug-Sep 2025, daily | BTC: 2 of 24 agent-model pairs beat buy-and-hold. ETH: 6 of 24, all one framework. Five-model majority votes on BTC: -0.5% to -9.1% vs +0.66% |
| CryptoTrade [18] | Daily backtest, 2023 | BTC bull window: buy-and-hold 39.7%, GPT-4 agent 26.4% |
| Gencay [20] | LLM-written strategies, deflated Sharpe | None certified; best fell from Sharpe 1.69 to 0.18 out of sample |

A 2026 survey found 1 of 19 empirical LLM-trading papers models transaction costs (V [21]). Conflicting positive result: one stock-selection system's developers report +2.18% a month vs +1.15% for equal weight over 19 live months (p = 0.003); a second cohort was not significant (V, abstract [22]).

## 2. Correlated outputs across vendors

- 71 models: same wrong answer 60% of the time when both err, vs 33% by chance. More accurate pairs correlate more (V [23]).
- 130 models: error similarity rises with capability (V [24]).
- GPT-4o, Claude Sonnet and Gemini 1.5 Pro on 568 Metaculus questions: pairwise error correlations 0.822, 0.748, 0.742; effective ensemble size about 1.3 of 3. Single-author preprint; 27% of questions possibly leaked (V [25]).
- GPT-5 and Gemini 3 Pro were largely interchangeable in a forecasting team (V [26]).
- 14 LLMs labelled financial news with 0.76-0.88 accuracy against vendor labels; all were at chance on actual market moves (V, abstract [27]).
- In live trading, changing the LLM moved outcomes less than changing the agent framework (V [17]).
- Conflicting: Nof1 reports clear model differences in risk appetite, direction bias, holding time and trade count under one prompt (V [1][7]). A Federal Reserve paper finds LLM agents herd less than humans in laboratory-style experiments (V, abstract [28]).
- I: those differences are in sizing and frequency, which a direction label does not capture. Error correlations of 0.74-0.82 make kappa of 0.87-1.00 on identical inputs unsurprising, at the upper end.

## 3. Documented value outside direction calls

- Headlines to returns: 159,137 headlines, Oct 2021 to May 2024, after the model cutoff. GPT-4 long-short Sharpe 2.97 before costs, unprofitable at 20 bps round trip, concentrated in small stocks and bad news. Sharpe by period: 6.54 (2021 Q4), 3.68 (2022), 2.33 (2023), 1.22 (Jan-May 2024). Intraday news must be traded within 15 minutes (V [29]).
- Bitcoin: ChatGPT scores of 113,781 headlines (2021-2024, daily) lift same-day R2 to 0.24 or more but give no significant out-of-sample forecast gain (V [30]).
- Earnings: one vendor benchmark reports 68% accuracy on estimate-revision direction (U [8]). The paper claiming 60% from GPT-4 statement analysis was withdrawn in Feb 2025 (V [31]).
- Research automation: LLM research agents declared outperformance in 16-44% of 110 no-signal samples, vs 8% for a Holm-adjusted test (V, abstract [32]). See also [20].
- Code: METR measured experienced developers 19% slower with early-2025 tools (CI +2% to +39%), and 18% and 4% less task time in a Feb 2026 update whose intervals span zero (V [33]).
- BTC/ETH at 2-4 hours: no study found. Nearby evidence is daily or minute-scale and negative or null [16][17][18][30]. The equity effect needs small caps, fast reaction and costs under 20 bps (I).

## 4. Retail base rates

| Population | Outcome | Tag |
|---|---|---|
| Taiwan day traders, 1992-2006 [34] | Under 1% reliably profitable net of fees | V |
| Brazil index-futures day traders who lasted 300+ days [35] | 97% lost; 0.4% out-earned a bank teller. Body text: 1.1% above minimum wage (U [36][43]) | V |
| EU retail CFD accounts [37] | 74-89% lose; average loss EUR 1,600-29,000; crypto CFD leverage capped at 2:1 | V |
| UK CFD clients [38] | 82% lost; crypto derivatives banned for retail from Jan 2021 [39] | V |
| Bitcoin app users, 95 countries, 2015-22 [40][41] | 73-81% likely lost on their initial investment | V |
| India individual equity-derivative traders [42][43] | 93% lost over FY22-FY24; 90.9% in FY25; 87.7% in FY26 | V |
| Australia CFDs; US retail FX; Korea index futures, as compiled in [43] | 68%; about 67%; about 75% lose | U |

Crypto perpetuals (V [44]): Hyperliquid, 27 Mar 2025 to 30 Jun 2026, 729,540 wallets. Manual front-end traders, read as mostly retail, lost $1.11 billion: $725 million fees (65%, I), $226 million net liquidations, $154 million voluntary trading. Market makers gained $208 million. Algorithmic takers roughly broke even. Front-end traders took liquidity on 85% of volume and paid 2.99 bps in fees. An industry count: about 400,000 retail wallets lost $280 million through six apps (U [45]).

Retail algorithmic traders: no profitability study found. In India 15% of individuals carry an algo flag (overstated, says the regulator) and both flagged and unflagged individuals lost in aggregate, while 99% of institutional and proprietary gross profit came from algo entities (V [43]). Across 888 user-written algorithms, backtest Sharpe explained under 2.5% of out-of-sample variation (V [46]).

## 5. Backtest haircuts

- Hurdle: t above 3.0 for a new factor (V [47]). 65% of 452 anomalies fail t 1.96 and 82% fail 2.78 (V [49]).
- Haircut: the customary discount is 50%. The multiple-testing haircut exceeds 50% below Sharpe 0.4 and is at most 25% above 1.0. Example: Sharpe 1.0 over 120 months with 100 assumed tests becomes 0.438, 52.0% off the autocorrelation-corrected 0.912. Return hurdle for 240 months, 10% volatility, 300 tests: 7.4% a year vs 4.4% single-test (V [48]).
- Minimum length: on 5 years of data, more than 45 independent configurations make an in-sample Sharpe of 1 near certain with zero skill. 7 suffice on 2 years. 10 on 1 year give an expected best Sharpe of 1.57. Bound: years < 2 ln(N) / (target Sharpe)^2 (V [52]).
- Deflated Sharpe example: Sharpe 2.5 over 5 years of daily data has a 90% chance of being above zero after selection, and clears 95% only with 46 or fewer trials (V [53]).
- Single test, t = Sharpe x sqrt(years) [48]: t of 2 needs 16, 4, 1 years at Sharpe 0.5, 1, 2; t of 3 needs 36, 9, 2.25 years (I).

| Source | Sample | Decay | Tag |
|---|---|---|---|
| McLean, Pontiff 2016 [54] | 97 predictors | Returns 26% lower out of sample, 58% lower after publication | V |
| Falck, Rej, Thesmar 2021 [55] | 72 strategies | Sharpe 43% lower after publication; 5 points more per later publication year | V |
| Suhonen, Lennkh, Perez 2017 [56] | 215 bank strategies | Median Sharpe 72% lower live (73% in other summaries); 18 of 215 improved | U |
| LLM agents [12][20] | Section 1 | 51-62%; 1.69 to 0.18 | V |

Conflict: Jensen, Kelly and Pedersen find most factors replicate (V [50]); Chen and Zimmermann attribute only 12% of in-sample returns to publication bias (V [51]).

## Not found or not opened

- Nof1 publishes no Season 1 final table now. Season 1 fees and fills come only from a third-party recomputation [6]. web.archive.org could not be fetched from this environment.
- No Season 2 results are public as of 2026-11-27.
- Refused after one retry: Bloomberg original (403); SSRN (bot check), which blocked the full Jia et al. paper, Suhonen et al., the SSRN version of Chague et al. and a paper reporting convergence of investment recommendations across five LLMs; Journal of Portfolio Management pages (login); AMS Notices (403, authors' preprint used); Business Standard and SCMP (403).
- The original blog post behind the 11-arena count was not found.
- Not found: an LLM text-signal study on BTC/ETH at 2-4 hours net of costs; the share of losing accounts in retail crypto perpetuals; a profitability study of retail algorithmic traders.
- InvestorBench [19]: abstract only; it reports no comparison with buy-and-hold.
- Not legible in my extracts: the trial count in the deflated Sharpe example [53]; the sample length behind the 25% haircut figure in [48]; which bar is which in the algo chart of [43].
- StockBench and LiveTradeBench model no transaction costs. Agent Market Arena and AI-Trader state no cost model.

## Sources

1. Nof1, Exploring the limits of large language models as quant traders, 2025-10-27. https://www.alphaarena.ai/blog/TechPost1 (date from https://www.alphaarena.ai/blog)
2. Alpha Arena home page, Season 1.5 banner and model chat, read 2026-11-27. https://www.alphaarena.ai/
3. Forklog, Four out of six AI models suffer losses in trading tournament, 2025-11-04. https://forklog.com/en/four-out-of-six-ai-models-suffer-losses-in-trading-tournament/
4. TradeRank, Alpha Arena leaderboard: final results, checked by its author 2026-11-12. https://www.traderank.ai/alpha-arena-leaderboard
5. iWeaver, Alpha Arena Season 1 results, 2026-08-04. https://iweaver.ai/blog/alpha-arena-ai-trading-season-1-results
6. tradingagentstack.com, Alpha Arena results recomputed from Hyperliquid data, 2026-10-29. https://tradingagentstack.com/alpha-arena-results/
7. Alpha Arena leaderboard, Season 1.5 aggregate index, read 2026-11-27. https://www.alphaarena.ai/leaderboard
8. Bloomberg (J. Lee), AI Bots Auditioning for Wall Street Trading Are Mostly Losing, 2026-05-06. Read as the Bloomberg Linea translation, 2026-05-09: https://www.bloomberglinea.com.br/2026/05/09/ia-vai-substituir-gestores-de-acoes-maioria-dos-modelos-perde-dinheiro-em-competicoes/ . Opening paragraphs: https://news.bloomberglaw.com/banking-law/ai-bots-auditioning-for-wall-street-trading-are-mostly-losing
9. Summaries of [8], May 2026. https://www.zerohedge.com/markets/wall-street-keeps-testing-ai-traders-most-are-still-underperforming ; https://www.kucoin.com/news/flash/ai-trading-models-struggle-in-live-market-tests-majority-of-systems-report-losses
10. Briefs, summary of AI trading arenas, 2026-11-07. https://www.briefs.co/?p=30327
11. Li, Kim, Cucuringu, Ma, FINSABER, arXiv 2505.07078, v1 2025-05-11, v6 2026-06-26, KDD 2026. https://arxiv.org/abs/2505.07078 ; https://arxiv.org/html/2505.07078v5
12. Li et al., Profit Mirage, arXiv 2510.07920, 2025-10-09. https://arxiv.org/html/2510.07920v1
13. Lopez-Lira, Tang, Zhu, The Memorization Problem, arXiv 2504.14765 v2, 2025-12-15. https://arxiv.org/html/2504.14765v2
14. Chen et al., StockBench, arXiv 2510.02209 v2, 2026-03-02. https://arxiv.org/html/2510.02209v2
15. Yu, Li, You, LiveTradeBench, arXiv 2511.03628, 2025-11-05. https://arxiv.org/html/2511.03628v1
16. Fan et al., AI-Trader, arXiv 2512.10971, 2025-12-01. https://arxiv.org/html/2512.10971v1
17. Qian et al., When Agents Trade (Agent Market Arena), arXiv 2510.11695 v2, 2025-10-30. https://arxiv.org/html/2510.11695v2
18. Li et al., CryptoTrade, arXiv 2407.09546, 2024-06-27, EMNLP 2024. https://arxiv.org/html/2407.09546v1
19. Li et al., InvestorBench, arXiv 2412.18174, 2024-12-24 (abstract only). https://arxiv.org/abs/2412.18174
20. Gencay, What survives honest evaluation?, arXiv 2608.27734, 2026-08-27. https://arxiv.org/html/2608.27734
21. Xia et al., Agentic Trading (survey), arXiv 2605.19337, 2026-05-19. https://arxiv.org/html/2605.19337v1
22. Fatouros, Metaxas, Signal or Noise in Multi-Agent LLM-based Stock Recommendations?, arXiv 2604.17327, 2026-04-19 (abstract only). https://arxiv.org/abs/2604.17327
23. Kim, Garg, Peng, Garg, Correlated Errors in Large Language Models, arXiv 2506.07962, 2025-06-09, ICML 2025. https://arxiv.org/html/2506.07962v1
24. Goel et al., Great Models Think Alike and this Undermines AI Oversight, arXiv 2502.04313 v2, 2025-06-12, ICML 2025. https://arxiv.org/html/2502.04313v2
25. Spiro, The Oracle's Fingerprint, arXiv 2605.00844, 2026-04-07. https://arxiv.org/html/2605.00844
26. Aitchison, Jeen, Shevlane, Day, Diversity is the Strength of the AI Crowd, arXiv 2606.29661, 2026-06-29. https://arxiv.org/html/2606.29661
27. Megahed et al., Reliable Decision Support with LLMs, arXiv 2505.14918 v2, 2025-12-19 (abstract only). https://arxiv.org/abs/2505.14918
28. Hansen, Lee, Financial Stability Implications of Generative AI, FEDS 2025-090, Sep 2025 (abstract only). https://www.federalreserve.gov/econres/feds/financial-stability-implications-of-generative-ai-taming-the-animal-spirits.htm
29. Lopez-Lira, Tang, Can ChatGPT Forecast Stock Price Movements?, arXiv 2304.07619 v6, 2025-10-28. https://arxiv.org/html/2304.07619v6
30. Fiszeder, Orzeszko, Pietrzyk, News sentiment analysis using ChatGPT for Bitcoin price dynamics, Journal of Big Data 13:106, 2026-04-30. https://link.springer.com/article/10.1186/s40537-026-01392-x
31. Kim, Muhn, Nikolaev, Financial Statement Analysis with Large Language Models, arXiv 2407.17866, withdrawn 2025-02-20. https://arxiv.org/abs/2407.17866
32. Liu, Evaluating LLM Research Agents as Tests of Return Predictability, arXiv 2611.04070 v3, 2026-11-24 (abstract only). https://arxiv.org/abs/2611.04070
33. METR, developer productivity update, 2026-02-24. https://metr.org/blog/2026-02-24-uplift-update/
34. Barber, Lee, Liu, Odean, The cross-section of speculator skill: Evidence from day trading, Journal of Financial Markets 18, 2014 (abstract). https://ideas.repec.org/a/eee/finmar/v18y2014icp1-24.html
35. Chague, De-Losso, Giovannetti, Day trading for a living?, FGV EESP working paper 525, 2020 (abstract). https://ideas.repec.org/p/fgv/eesptd/525.html
36. Quantpedia, Retail Day Trading is an Uphill Battle, 2019-09-04. https://quantpedia.com/retail-day-trading-is-an-uphill-battle/
37. ESMA, press release on CFDs and binary options, 2018-03-27. https://www.esma.europa.eu/node/84933
38. FCA, FCA proposes stricter rules for contract for difference products, 2016-12-06. https://www.fca.org.uk/news/press-releases/fca-proposes-stricter-rules-contract-difference-products
39. FCA, FCA bans the sale of crypto-derivatives to retail consumers, 2020-10-06. https://www.fca.org.uk/news/press-releases/fca-bans-sale-crypto-derivatives-retail-consumers
40. Auer et al., BIS Working Paper 1049, 2022-11-14. https://www.bis.org/publ/work1049.htm
41. Cornelli et al., BIS Bulletin 69, 2023-02-20. https://www.bis.org/publ/bisbull69.htm
42. SEBI, press release 37/2024 on FY22-FY24 losses, 2024-09-23. https://www.sebi.gov.in/media-and-notifications/press-releases/sep-2024/updated-sebi-study-reveals-93-of-individual-traders-incurred-losses-in-equity-fando-between-fy22-and-fy24-aggregate-losses-exceed-1-8-lakh-crores-over-three-years_86906.html
43. SEBI, Profitability of Individual Traders in the Equity Derivatives Segment (FY25-FY26), Aug 2026 (PDF). https://www.sebi.gov.in/sebi_data/attachdocs/aug-2026/1787233506209.pdf
44. Jia, Moallemi, Wang, Zeng, Who Loses and Why? Market Microstructure of Perpetual Futures (extended abstract), AFT 2026, 2026-10-02 (PDF). https://drops.dagstuhl.de/storage/00lipics/lipics-vol395-aft2026/LIPIcs.AFT.2026.36/LIPIcs.AFT.2026.36.pdf
45. Toobit news, Retail wallets lose $280 million trading Hyperliquid perpetuals, 2026-10-19. https://www.toobit.com/en-US/news/retail-wallets-lose-280-million-trading-hyperliquid-perpetuals
46. Wiecki, Campbell, Lent, Stauth, All that glitters is not gold, 2016-03-09 (PDF copy of SSRN 2745220). https://c.mql5.com/forextsd/forum/208/All%20that%20Glitters%20Is%20Not%20Gold%20-%20Comparing%20Backtest%20and%20Out-of-Sample%20Performance%20on%20a%20Large%20Cohort%20o.pdf ; abstract also at https://quantpedia.com/quantopians-academic-paper-about-in-vs-out-of-sample-performance-of-trading-alg/
47. Harvey, Liu, Zhu, ...and the Cross-Section of Expected Returns, NBER w20592, Oct 2014; RFS 2016 (abstract). https://www.nber.org/papers/w20592
48. Harvey, Liu, Backtesting, Journal of Portfolio Management, Fall 2015 (PDF). https://people.duke.edu/~charvey/Research/Published_Papers/P120_Backtesting.PDF
49. Hou, Xue, Zhang, Replicating Anomalies, RFS 33(5), 2020 (abstract). https://ideas.repec.org/a/oup/rfinst/v33y2020i5p2019-2133..html
50. Jensen, Kelly, Pedersen, Is There a Replication Crisis in Finance?, NBER w28432, Feb 2021; JF 2023 (abstract). https://www.nber.org/papers/w28432
51. Chen, Zimmermann, Publication Bias and the Cross-Section of Stock Returns, FEDS 2018-033, May 2018 (abstract). https://www.federalreserve.gov/econres/feds/publication-bias-and-the-cross-section-of-stock-returns.htm
52. Bailey, Borwein, Lopez de Prado, Zhu, Pseudo-Mathematics and Financial Charlatanism, preprint 2014-04-01; Notices of the AMS, May 2014 (PDF). https://carmamaths.org/jon/backtest.pdf
53. Bailey, Lopez de Prado, The Deflated Sharpe Ratio, 2014-07-31; Journal of Portfolio Management 2014 (PDF). https://www.davidhbailey.com/dhbpapers/deflated-sharpe.pdf
54. McLean, Pontiff, Does Academic Research Destroy Stock Return Predictability?, Journal of Finance 71(1), Feb 2016 (PDF copy). https://gwern.net/doc/economics/2016-mclean.pdf
55. Falck, Rej, Thesmar, Why and how systematic strategies decay, arXiv 2105.01380, 2021-05-04 (PDF). https://arxiv.org/pdf/2105.01380
56. Bailey, Backtest overfitting in smart beta investments (summary of Suhonen, Lennkh, Perez, JPM 2017), 2017-08-11. https://mathinvestor.org/2017/08/backtest-overfitting-in-smart-beta-investments/
57. Decrypt, AI Crypto Trading Showdown, 2025-10-20. https://decrypt.co/345006/ai-crypto-trading-showdown-deepseek-grok-winning-gemini-implodes
