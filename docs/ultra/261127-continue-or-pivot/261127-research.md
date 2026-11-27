# MarketDump: continue, suspend or pivot - research and recommendation

## 1. Recommendation

**Stop. Do not continue in the current direction, and under the answers you gave today do not start another strategy family. Shut the processes down and archive the project (Option A, keeping the repository). Section 7 defines the one test worth running first if your capital or your purpose ever changes.**

Five reasons:

1. **The record shows no edge, before or after costs.** The 190 trades lost 14.4 bps each. A coin flip through the same bracket loses exactly the fees, about 11 bps [own, section 4.1]. The "6.5 bps of gross edge" in the dossier comes from the first 132 trades; the full tape gives -2.7 bps (section 3).
2. **Outside evidence does not support the hours horizon either.** I found no verified published result in which a 2-to-4-hour trend rule on BTC or ETH alone survives a 10 bps round trip [R3-4, R3-10]. Frontier LLMs trading with real money mostly lost. In Alpha Arena's first season, on crypto perpetuals, two of six models ended in profit and the six together lost 28 to 30% [R4-3, R4-6; secondary sources]. In its next season, on equity perpetuals, 6 of 32 accounts ended above their start and fees took 16.5% of the capital [R4-7].
3. **The untried ideas inside the current frame do not rescue it.** Maker-first saves about 4 to 5 bps a trade, not 11, and has nothing to protect while the gross result is zero [R1-1, R1-5]. BTC and ETH funding carry paid about 2.1% net over the last 12 months against 3.7% on T-bills [own, R2-8, R2-16]. Twenty coins add up to about 1.6 independent directional bets where two give 1.1 to 1.25 [R3-26, own].
4. **The method cannot confirm a realistic edge at an affordable pace.** Detecting a real +10 bps a trade at two symbols and 120-minute cycles takes about 2,100 trades, which is 20 months [own, section 4.3]. Confirming a slow strategy to the usual standard takes years. Section 7's test is therefore a cheap filter, and I do not present it as proof.
5. **Under $10,000 of capital the prize is small.** Inference: if the best-supported alternative has a real edge at a realistic fraction of its published strength, it earns about $600 to $1,300 a year on $10,000, with drawdowns of $1,500 to $3,000, for roughly 100 hours of work in the first year and 50 a year after (section 6). I put the chance that the edge is real at one in four to one in three, which makes the expected value $150 to $400 a year.

About the budget you named ($500 a month, 30+ hours a month): do not spend it here. The pre-park stack cost $490 a month, which is 59% of $10,000 a year [ledger:660], and nothing in this research turns cash into edge. The committee showed no directional edge on the trades it took and matched a free 4-hour trend rule [ledger:593, ledger:621]. Santiment had no consumer in the v2 path and its own 90-day test expired unmet [ledger:603]. One replay contrast did favour the committee's abstention in choppy markets, with a lower bound of +0.002 [ledger:623]; the committee lane still lost 12.7R in Gate B1 [ledger:654].

The recommendation flips if one of these becomes true:

- **Capital.** You would put about $50,000 or more behind a strategy that passed. Inference: a 5 to 10% a year excess return is then $2,500 to $5,000, which justifies the hours of the section 7 test and a demo run. It does not make the bet safe: after a PASS the odds that the edge is real are still about even (section 7.3).
- **Purpose.** Learning or a public write-up becomes a goal in its own right. Then the section 7 test and Option D are worth their hours whatever the dollar result.
- **Funding regime, together with capital.** BTC funding on Bybit holds above about 8% annualised for 90 days, which is T-bills plus 4 points. It was 12.0% in 2024 and 2.9% over the last 12 months [own]. Inference: on $10,000 that is under $300 a year above T-bills, so it flips nothing without the capital condition. Re-checking takes minutes with the public API.
- **New evidence.** A published, costed, out-of-sample result at the hours horizon on majors. The nearest things found are a gross-only result on BTC and an unreviewed preprint on 150+ coins (section 4.4).

## 2. About this document

Written 2026-11-27 from the dossier in this folder (`261127-context.md`), the ledger, six evidence files and computations made today. Like the rest of `docs/ultra/`, it is point-in-time research: `docs/ops/loop/ledger.md` stays authoritative for every keep, revert and reject. Producing it changed nothing in production and committed nothing.

It assesses a software and research project. It is not investment advice and I am not a licensed adviser. Whether real money ever goes behind a strategy is your decision.

**Citations.** `[ledger:N]` is a ledger line. `[DB]` is a small read-only query run today on a production table of at most a few thousand rows. `[own]` is a computation made today from public data; Appendix A gives the method. `[R3-7]` is source 7 of evidence file R3. The six files `261127-evidence-r1-...` to `r6-...` in this folder hold the figure or quote behind each claim and say how each source was read; section 10 repeats the URLs. A sentence that starts with "Inference:" is my reasoning.

**Your answers, which the recommendation is conditioned on.**

| Question | Your answer |
|---|---|
| What is the project for now? | Make money |
| Real capital behind a strategy that passed | Under $10,000 |
| Budget for the next 3 months | As before: about $500 a month and 30+ hours a month |
| Must AI be in the decision path? | No |

The second and third answers pull against each other: that budget is about 60% of that capital per year. The recommendation follows the capital figure, because it bounds what any strategy can earn.

## 3. Spot-check of the dossier

I checked the dossier against the ledger and, for tables of a few hundred or thousand rows, against the production database.

**Confirmed.** Trade count, win rate, average and sum of per-trade PnL, exit mix and monthly split; AI spend of $478.30 over 4,173 calls and its split by provider; 200 decisions (94 long, 106 short); 889 non-actions; 4,023 analysis results [DB]. The ledger lines the dossier cites (581, 582, 593, 603, 607, 613, 623, 628, 660, 674, 677-684) say what the dossier says they say. So does every row of its experiment table that I sampled: Loops 8, 11, 19, 29, 30, 34, 35 and 36, the Loop 25 close, the prior-forming backtests, Gate B1 and Gate B2. `direction_evaluations` has 2,432 rows against the dossier's 2,428, which is two new rows per cycle.

**Four corrections that change how the record reads.**

1. *The demo-equity change is not the bot's result.* Across the 90 BTC closes, `portfolio_equity_at_close` minus cumulative realised PnL equals 99,674 + 1.04 x the BTC price, with R2 = 0.99 [own regression on DB]. A Bybit demo account starts with 50,000 USDT, 50,000 USDC, 1 BTC and 1 ETH [R2-40], so most of the move from 169,407 to 165,221 is that coin marked to market while BTC fell. The bot's realised result is the sum of `pnlAbsolute`: **-$1,369.42** over 190 trades (June -$677.68, July -$691.75) on an average position of about $4,950 [DB]. That is -0.8% of the demo account, not -2.5%. The ledger's "max drawdown -5.86% / -$9,950" [ledger:582] is contaminated the same way: on realised PnL the largest drawdown is $2,554 [own on DB]. The loss halts are not affected, because they sum realised PnL (`strategy/src/main/kotlin/com/marketdump/strategy/RiskManagerImpl.kt:198`), and neither is the per-trade Sharpe in `kpis.sql`. The equity-based drawdown query is (`docs/ops/loop/sql/kpis.sql:96`), and so is the equity that position sizes are taken from.
2. *The "6.5 bps of gross edge" belongs to an earlier, better tape.* The ledger derived it on 2026-07-10 from the first 132 outcomes: -5.2 bps net plus 11.7 bps of modelled execution drag [ledger:582, ledger:593]. The same arithmetic on all 190 trades gives -14.4 + 11.7 = **-2.7 bps**. The first 132 trades averaged -5.7 bps and the last 58 averaged -34.4 bps [own on DB]. The final record does not show a small edge buried under costs. It shows no edge before costs, inside wide error bars (section 4.1).
3. *The maker-first saving was modelled at about 11 bps a trade [ledger:613]; about 4 to 5 bps is realistic.* The model counted 2 bps of slippage saved per leg and both legs as maker. Measured, a $5,000 market order costs about 0.01 to 0.03 bps against mid [R1-3], so fees are 11.0 of the 11.7 bps. In a bracket only the entry and the take-profit can rest as maker orders; the stop stays a taker. Inference: at the realised 37.9% win rate, fees fall from 11.0 to about 6.2 bps a trade, a nominal saving of 4.8 bps, and about 4 bps after adverse selection on the entry [R1-1, R1-5, R1-6].
4. *The ADR-001 stop rule came due around 2026-08-30 and, read literally, failed on that date.* BTC closed at 77,639 on 2026-08-30 against a 73,650 open on 2026-06-01, which is +5.4% [own, Bybit daily candles]. The bot stood at -$1,369 and flat. Today BTC is about 16% below its 2026-06-01 open, so the literal comparison has since flipped. A long/short book that deploys 3% of the account cannot be compared usefully with a fully invested benchmark, so the rule is a poor instrument. Gate B2's terminal fail on 2026-08-26 did its job in practice. What is missing is a ledger entry that says so.

**Three omissions that matter for the options.**

- *What the 41 million events are.* By Postgres column statistics, without a table scan: 61% `PRICE_UPDATE`, 38% `DERIVATIVE_METRIC` (funding rate and open interest), 0.5% `LIQUIDATION_EVENT` (about 200,000 rows), under 0.1% on-chain metrics and candles [DB catalog]. A price update stores the last price, 24-hour volume and 24-hour change (`core/src/main/kotlin/com/marketdump/core/model/MarketEvent.kt:28`). There is no bid, ask, order book or trade print, and only BTCUSDT and ETHUSDT. The table cannot simulate a maker fill. Everything in it except the liquidation stream can be downloaded again from Bybit for free, prices at finer grain and funding and open interest at coarser grain [R5-1, R5-4, R5-5, R5-6, R5-9].
- *Selling the evaluation harness is already off the table.* The operator rejected it permanently in Loop 37 [ledger:593]. Option D does not reopen it.
- *Three "not tried" ideas were already argued down inside the loop.* Loop 25's research round recorded: "REJECTED by evidence: symbol diversification (false comfort), mean-reversion / trading-the-chop (cost+attribution), regime-switch meta-classifier (overfit)" [ledger:424]. That was a research judgement at the 2-hour cadence, not a registered test. Section 4.3 agrees with it on breadth.

## 4. What the evidence says

Sections 4.1 to 4.9 answer the five research questions of the dossier's section 11.

### 4.1 The project's own record

**It does not show an edge.** The win rate is 37.9% (72 of 190; 95% interval 31% to 45%) [DB, own]. A driftless price hits the take-profit of this bracket 38.9% of the time (average stop 1.13% away and average target 1.78% away, before fees), and the realised average win and loss put breakeven at 42.7% [own]. A coin flip through the same bracket therefore loses the fees, 11 bps a trade; the bot lost 14.4. In the 146-case horse race the committee and a random-direction arm differed by +0.001R a trade [ledger:621]. Both registered gates were negative [ledger:651, ledger:677].

**It does not prove the absence of one.** Mean -14.4 bps a trade, standard deviation 150 bps, t = -1.33, or -1.09 when trades are grouped by day. The 95% interval for the true net result is -36 to +7 bps a trade [own on DB]. One contrast in the ledger points the other way: on a reconstructed candidate set the committee's abstention in choppy markets was worth +90R with a lower bound of +0.002 [ledger:623]. It was never confirmed on fresh data.

**The gates could not have settled it.** Gate B2 required at least 30 trades and a bootstrap lower bound above zero [ledger:662]. Inference: with outcomes of +1.6R or -1R the per-trade standard deviation is about 1.27R, so 30 trades clear a 95% lower bound only if they average +0.38R to +0.45R each, which means winning 53 to 56% of the time where chance gives 38.5%. A strategy with a real edge of +0.1R a trade, which would be an excellent result, passes that clause between one time in nine and one time in sixteen.

So "every family failed its bars" is weaker evidence against a small edge than it sounds, and there is still no evidence for one. The useful conclusion is about method. Inference: gates of two to four weeks on two correlated symbols can pass only an edge of about +0.4R a trade. Only the best published backtests of slow trend rules show an edge of that size (section 4.4), and nothing at the hours horizon does.

### 4.2 Costs and the holding period

Typical price moves grow with the holding period. Fees do not. From three years of Bybit hourly candles, 2023-11-27 to 2026-11-27, at the 11.7 bps round trip the ledger models, of which 11.0 is the fee schedule [own, ledger:593, R1-1]:

| Holding period | Mean absolute BTC move | The round trip as a share of it | Direction accuracy needed to break even |
|---|---|---|---|
| 2 hours | 0.46% | 25% | 63% |
| 4 hours | 0.66% | 18% | 59% |
| 12 hours | 1.18% | 10% | 55% |
| 1 day | 1.72% | 7% | 53% |
| 3 days | 2.98% | 4% | 52% |
| 7 days | 4.65% | 2.5% | 51.3% |
| 30 days | 10.4% | 1.1% | 50.6% |

The last column is for a simple bet held to the horizon: 0.5 + cost / (2 x mean move). Inference: halving the cost with maker orders moves the 12-hour requirement from 55% to under 53%, and holding for weeks moves it under 52% at full taker fees. In the bot's own bracket terms the gap was 37.9% won against 42.7% needed.

On Bybit the cost is almost all fee. The lowest tier pays 5.5 bps taker and 2.0 bps maker, no retail tier gets a rebate, and the market-maker programme pays rebates only above a share of exchange maker volume [R1-1, R1-2]. Inference: that share is roughly $90 million a month, against the bot's $1 million of total volume [R1-3]. The quoted spread on BTCUSDT and ETHUSDT was one tick, 0.02 and 0.06 bps, in every snapshot [R1-3]. Funding adds about 2 bps to a 48-hour long on average [R1-3].

### 4.3 Sample size and calendar time (question 3)

The tape has a per-trade standard deviation of 150 bps and 3.4 trades a day. Trades on the same day move together, which inflates the variance by about 1.5 times: the t-statistic falls from -1.33 to -1.09 when trades are grouped by day. Detecting a true net edge at 5% significance, one-sided, with 80% power then needs [own on DB]:

| True net edge per trade | Trades needed | Calendar time at 2 symbols and 120-minute cycles |
|---|---|---|
| +5 bps | 8,250 | 6.7 years |
| +10 bps | 2,060 | 20 months |
| +20 bps | 520 | 5 months |
| +30 bps | 230 | 10 weeks |

Treating trades as independent would cut each row by a third.

**Widening the universe does not change this materially for a directional strategy.** Same-day BTC and ETH trade results in the tape correlate at 0.67 [own on DB]. Large-cap coins correlate 0.6 to 0.9 with each other and with BTC [R3-26, R3-27, R3-28]. Inference: N positions with average correlation rho carry N / (1 + (N - 1) x rho) independent bets, so two coins give 1.1 to 1.25, twenty give about 1.6, and the limit is 1.7. Going from 2 to 20 coins raises the t-statistic about 1.2 times and cuts calendar time by about a quarter. A published backtest agrees: trend Sharpe is 1.44 with 5 assets, 1.57 with 20 and 1.54 with 50 [R3-7]. Breadth helps a market-neutral, cross-sectional design much more (section 4.4).

**For a slow strategy the unit is years.** The t-statistic of a strategy is its Sharpe ratio times the square root of the years observed, so a true Sharpe of 1 needs 4 years to reach t = 2 and 9 years to reach t = 3 [R4-48]. The literature's hurdle for a new strategy is t above 3 [R4-47]. Inference: no forward paper run of a few months can confirm a realistic strategy. It can only check that the live system does what the backtest says.

**Backtests deserve a haircut.** Published strategies lose 26% of their return out of sample and 43 to 58% after publication [R4-54, R4-55]. The customary discount on a backtested Sharpe is 50%; a formal multiple-testing correction takes more than that from weak strategies and at most 25% from strong ones [R4-48]. Across 888 user-written algorithms, backtest Sharpe explained under 2.5% of out-of-sample variation [R4-46].

### 4.4 Published evidence on directional strategies (question 1)

**Hours horizon.** A walk-forward study of hourly BTC data from 2011 to 2019 found a "notable absence of profitable intra-day trend following strategies" even with negligible costs [R3-4]. A 2026 review of 23 studies finds predictability at the daily horizon, not hourly, and doubts that it survives costs [R3-10]. Three results point the other way, and none is a costed trend rule on BTC and ETH alone:

- a 120-minute cross-sectional reversal on 40 coins, profitable after 15 bps a side, with three months of out-of-sample data from 2018 [R3-11];
- an unreviewed 2026 preprint on 150+ perpetuals with 6-hour bars that reports an out-of-sample Sharpe of 1.62 at 12 bps a fill and -0.31 in bear regimes, re-optimises monthly and dates its test period inconsistently [R3-12];
- a practitioner study of an intraday BTC trend ensemble with a gross Sharpe of about 1.6 for 2018-2025, concentrated around the Monday Asia open, with no net figure [R3-13].

**Days to weeks.** This is where the support is. The strongest backtest is a long-only ensemble of Donchian breakouts with 5-to-360-day lookbacks: Sharpe 1.56 on BTC and 1.51 on ETH net of 10 bps, 2015-01 to 2025-03 [R3-7]. Those two sit near the top of the paper's own table: across its 40 coins the median Sharpe is 0.80, BTC ranks second and ETH third, and the authors concede selection bias [R3-7; addendum 2 of file R3]. Rules built on 10-to-50-day moving averages or highs kept working out of sample in two other studies, somewhat more weakly and without costs [R3-4, R3-6]. The short-lookback rules win only 34 to 49% of trades and live on winners 3 to 9 times the size of losers, with trailing exits [R3-7]. That is a different shape from a fixed 1.6 reward-to-risk bracket.

**The live record since 2025: poor in absolute terms, mixed against bitcoin.**

| | 2025 | Later period |
|---|---|---|
| Galaxy index of directional quant crypto funds, net of fees [R3-17] | -9.95% | -8.77% in 2026 to October |
| Four-EMA bitcoin trend ETF [R3-18, R3-19] | +4.81% | liquidated October 2026 |
| 10/20-day-EMA bitcoin ETF [R3-21] | launched 2024-12 | -12.28% in the year to 2026-09-30 |
| Bitcoin [R3-17, R3-20] | -6.40% | -11.46% in 2026 to October; about -27% in the year to 2026-09-30 |

The quant-fund index made +55.87% and +60.82% in 2023 and 2024 [R3-17]. One data provider disagrees with it for the later period and shows quant directional funds up 30.2% from January 2025 to August 2026 [R3-23]. Trend systems stay under water for long stretches: the SG Trend Index of diversified managers fell 20.4% from 2024-05 to 2025-05 [R3-24]. Inference: a system with a true Sharpe of 1.5 still loses money in about a quarter of two-month windows, so the project's failed gates say little about slow trend either way.

**Momentum across coins.** This is the design that breadth helps. Early samples show large gross returns: about 3% a week in 2014-2018 across 1,707 coins [R3-29]. A machine-learned trend factor earned 1.9 to 2.45% a week net of 30 to 60 bps among the largest 100 coins through 2022-05, at 68% weekly turnover [R3-30]. Across all coins above $1 million the two-week momentum spread was still 2.1% a week after 2020, costs not stated [R3-16]. Among the 30 largest coins momentum earned 1.74% a week to mid-2020 and was negative afterwards [R3-14].

**Families with public evidence of surviving costs.** Slow trend, in backtests through early 2025. Carry and other market-neutral trades at professional scale: Galaxy's market-neutral fund index made +11.70% in 2025 and +4.62% in 2026 to October, net of fees [R6-2, R6-3]. Neither is the family this project ran.

### 4.5 LLM-driven trading and retail base rates (question 1)

You said AI need not stay in the decision path. The evidence says the same.

- In the first Alpha Arena season six frontier models traded perpetuals with $10,000 each for 17 days: two ended in profit, the six together lost 28 to 30%, and fees were 8.8% of the capital [R4-3, R4-6; secondary sources]. In season 1.5, on equity perpetuals, 6 of 32 accounts ended above their start, total equity fell 35.2% and fees were 16.5% of capital [R4-7].
- In a live academic test on crypto, all six models lost 12 to 19% over two weeks in which the market index lost 14% [R4-16]. In another, 2 of 24 agent-model pairs beat buy-and-hold on BTC [R4-17]. A 2026 survey found that 1 of 19 empirical LLM-trading papers models transaction costs [R4-21].
- Models from different vendors make the same mistakes. Across 71 models, two that are both wrong give the same wrong answer 60% of the time against 33% by chance [R4-23]. Three frontier models on 568 forecasting questions had pairwise error correlations of 0.74 to 0.82, an effective ensemble of about 1.3 out of 3 [R4-25]. Inference: the committee's kappa of 0.87 to 1.00 [ledger:564] is in line with this literature.
- Where LLMs have documented value it is in reading text quickly: headline sentiment gave a pre-cost Sharpe of 2.97 in US stocks, unprofitable at 20 bps a round trip, concentrated in small caps and decaying from 6.5 to 1.2 over 2021-2024 [R4-29]. For bitcoin, LLM news sentiment gave no significant out-of-sample forecast gain [R4-30]. No study was found for BTC or ETH at 2 to 4 hours.

Retail base rates point the same way. On Hyperliquid from March 2025 to June 2026, traders using the manual front end lost $1.11 billion, of which $725 million was fees; market makers gained $208 million and algorithmic takers roughly broke even [R4-44]. Fewer than 1% of Taiwanese day traders were reliably profitable after fees [R4-34]. 97% of Brazilian futures day traders who persisted lost money [R4-35]. 93% of Indian individual derivatives traders lost over fiscal years 2022 to 2024, then 91% and 88% in the two years after [R4-42, R4-43].

### 4.6 Funding and basis carry (question 2)

I measured this directly. Before pulling data I wrote down a bar: carry on BTC and ETH is worth a build only if the net return on capital over both the trailing 12 and 24 months beats the 3-month T-bill by 3 points, funding is negative in no more than 25% of intervals, and no 90-day window loses more than 0.5%. Then I summed Bybit's published 8-hour funding rates for both contracts over their whole history [own; a research agent's independent pull matches, R2-8].

| Period | BTC funding, annualised | ETH | Intervals negative, BTC / ETH | 3-month T-bill |
|---|---|---|---|---|
| 2021 | 38.3% | 43.0% | 9% / 3% | 0.05% |
| 2022 | 3.0% | 2.0% | 28% / 30% | 2.0% |
| 2023 | 8.9% | 8.6% | 9% / 12% | 5.1% |
| 2024 | 12.0% | 12.5% | 11% / 11% | 5.0% |
| 2025 | 5.1% | 4.8% | 18% / 22% | 4.1% |
| 2026 to 11-27 | 2.9% | 2.5% | 27% / 29% | 3.7% |
| Trailing 12 months | 2.9% | 2.4% | 27% / 29% | 3.7% |
| Trailing 24 months | 4.5% | 4.5% | 22% / 24% | 3.9% |

After 0.36% a year of entry and exit costs and a 10% margin buffer, the trailing-12-month net is about 2.1% against 3.7% on T-bills, and the trailing-24-month net is about 3.75% against 3.9%. **The bar fails on three of its four clauses.** On $10,000 the last twelve months of BTC and ETH carry paid about $260 before costs.

Outside sources agree that the trade has been competed away. Published Sharpe ratios of 3 to 12 come from samples that start in 2020 and assume maker fees or no costs [R2-11, R2-13]. A third study reports 6.45 for 2020 to 2025, 4.06 from 2024 and a negative figure in 2025 [R2-14]. The yield on Ethena's sUSDe, a proxy for the trade at scale, fell from 17.5% in 2024 to 4.3% in 2026 [R2-15]. The 3-month CME bitcoin basis has paid less than the two-year Treasury since February 2026 [R2-22].

The risks do not shrink with the yield. On 2025-10-10 more than $19 billion of leverage was liquidated in a day and auto-deleveraging closed some hedged shorts, leaving the spot leg exposed [R2-30, R6-32]. Exchange failure is the other tail: FTX in 2022 [R2-24], and withdrawal suspensions reported at Bitget in September 2026 and Binance in October 2026 [R2-26, R2-27].

Carry in small coins pays more on paper and breaks more. Among 55 liquid Bybit alt perpetuals, a short collected a median of 1.5% in funding over the last 12 months, paid funding on 42% of them, and paid 96% on the worst. Shorting each month the fifth with the highest funding the month before collected 7.4% annualised before fees and hedge costs, with 2 losing months in 11 [R6-1]. An academic study of funding rates across 26 venues found that only 40% of the best cross-venue opportunities made money after costs [R6-13].

### 4.7 Maker-first, cheaper venues, a wider universe (question 2)

**Maker-first does not fit, for three reasons.**

- The saving is about 4 to 5 bps a trade against a measured -14.4 bps (section 3, correction 3).
- Passive fills are selected against you. In a live experiment with 232,897 minimum-size orders at the best quote on the Binance BTC perpetual, an order filled with probability 1 when the next price move was zero or adverse and 0 when it was favourable; one-second markouts were -0.06 to -1.16 bp [R1-5]. A simulation on Bybit perpetuals put the ten-second cost at 0.84 bp [R1-6]. For signals, one practitioner simulation found that the trades which would have filled passively returned -4.3 bps and those that would not have filled returned +4.9 bps [R1-9]. These studies use signals of seconds to minutes; nothing published prices missed fills for a multi-hour signal.
- It cannot be tested on the demo account or on the collected data. Bybit states that on demo "executed orders don't enter the actual order book" [R1-13], so a demo fill says nothing about queue position or adverse selection, and the collected data has no bid or ask (section 3). Valid tests exist, in three grades. The ledger planned a shadow trace: no orders, each signal checked against live best-bid-and-offer snapshots [ledger:597, ledger:613]. A queue-aware simulation can run on Bybit's free order-book and trade files, a few hundred megabytes for each day simulated [R5-1, R5-2, R5-31]. Real minimum-size orders on the live exchange measure it directly and need your explicit approval under `AGENTS.md`. None is worth building for a signal with no gross edge.

**Cheaper venues exist, and they do not create a signal.** Taker round trips of about 1 to 2 bps are available on Lighter and on MEXC's BTC contract, and maker fees are zero on several venues [R1-20, R1-23, R1-25]. Inference: with the fees removed entirely the measured record is still -3.4 bps a trade, and a test would still need about 20 months. I did not assess which venues are open to you or what counterparty risk they carry.

**A wider universe adds little** for a directional strategy (section 4.3). It adds cost: median spreads were 1.7 bps for the coins ranked 3 to 20 by turnover and 2.1 bps for ranks 21 to 50, against 0.02 bps for BTC [R3-32]. Minimum order sizes are not the obstacle: 97.5% of Bybit's USDT perpetuals accept a $5 order [R6-1].

**A longer holding period is the one change that fits the cost structure** (section 4.2). That is the family specified in section 7.

### 4.8 What the assets are worth elsewhere (question 5)

- **Market data: replaceable, except liquidations.** Bybit publishes trade files back to 2020, order books from 2023, and candles, funding and 5-minute open interest through its public API [R5-1, R5-2, R5-4, R5-5, R5-6]. Liquidations exist only as a live stream [R5-9]. Tardis has Bybit's liquidation history from 2025-02-25 at $350 to $700 a month and up [R5-16, R5-17], and a free community set holds 346,269 Bybit liquidation rows for one month of 2026 [R5-23].
- **Pipeline: commodity outside the JVM.** Freqtrade (57,000 GitHub stars) and NautilusTrader (32,000) cover Bybit ingestion, demo execution, dry runs and backtests, and NautilusTrader simulates queue position for limit orders [R5-24, R5-25, R5-31]. No JVM or Kotlin project with comparable Bybit coverage was found [R5-24]. Inference: the code is worth keeping if you keep working in Kotlin, and worth little to anyone else.
- **Findings: sound, and already in print.** That LLM agents do not beat simple rules and that multi-model agreement is not independent evidence are both published [R5-40, R5-46, R5-47]. Inference: a pre-registered live log with measured kappa would confirm that literature, not extend it. Public interest in comparable negative results has been modest: 12 to 39 points on Hacker News, and 194 downloads for a comparable dataset of LLM trading decisions [R5-48, R5-52].
- **Reusable for a slow-trend forward run.** Bybit execution and reconciliation, the risk rails, the direction-source seam from Loop 37, the public candle fetcher and the watchdog [ledger:595]. Not reusable as they stand: the replay harness, which is bound to fixtures of committee decisions; the ATR bracket exits; and the equity-based drawdown figures and sizing base, which include the demo wallet's own coin (section 3, correction 1).

### 4.9 Keeping the option open without another silent outage (question 4)

Nothing has to run for the option to stay open. The code is in git, the 2026-11-03 dump is on this Mac and is close to complete because the database was down from about 2026-11-04 until today, and the data the collector adds can be downloaded later. The dark trend journal feeds no registered experiment [ledger:684].

If something does keep running, three things would have caught the outage:

- **A notification channel.** Coolify sends a disk-usage warning only to an enabled channel (email, Telegram, Discord, Slack, Pushover or webhook), and by default checks once a day at an 80% threshold [R5-58, R5-59, R5-60]. Inference: with no channel enabled the warning has nowhere to go, which fits what the dossier found.
- **A monitor outside the server.** Inference: Coolify on the same host cannot report that the host is full or down. A free healthchecks.io account takes a ping from a cron job that tests free disk space, and alerts both on a failed check and on a missing ping [R5-53, R5-63].
- **Retention.** Either stop persisting price and derivative ticks, which are 99% of the rows and replaceable, or partition `market_events` by time and drop old partitions [R5-64].

Storing the archive costs nothing: up to 10 GB is free on Backblaze B2 and Cloudflare R2 [R5-69, R5-71]. A server of this size costs about EUR 5 to 20 a month [R5-73, R5-74, R5-75], and this one also hosts TgSummary.

## 5. The options

| | Cash | Hours | Keeps | Loses | Kill or restart criterion | First step |
|---|---|---|---|---|---|---|
| A. Stop | $0 | 3 to 5, once | Repository, ledger, the 2026-11-03 dump, this research | The running collector and dark journal | Restart only on a section 1 flip, and then only through a registered offline test | Stop the collector |
| B. Suspend cheaply | Server share | 4 to 8 once, then about 1 a month | A running base and the liquidation feed | Nothing today; keeps the outage and credential risks | No experiment registered by 2027-02-28, or an alert unacknowledged for 7 days: convert to A | Wire the external heartbeat and a notification channel |
| C. New family | $0 | About 15 for the test; after a pass about 85 more in the first year and about 50 a year from then | Execution, reconciliation, risk rails, loop discipline | The committee, the 2-hour cadence, bracket exits, most of the replay harness | Test fails: do not build, and no second look at that window | Record the two rulings and the registration in the ledger before any code |
| D. Pivot | $0 | 15 to 25 for a write-up | The findings, in public form | Nothing | Not drafted within 4 weeks of starting: drop it | Decide what may be public; one-page outline |

Hour figures are my estimates.

### A. Stop (recommended)

Stop the application and the database and keep everything else. In the dossier's terms this is Option A, or equally Option B with the collector switched off. The difference from B is that no process runs, so nothing needs watching.

The first step is to stop the collector. Nothing it writes is needed by any registered or proposed test, and it is what fills the disk. That decision is being taken in the other session; this is the research input to it. The dossier warned that the 03:00 UTC backup would refill the disk (its section 8). The session that recovered production has since told this one that the backup is paused; I did not verify that. It should stay paused until there is room for it: about 560 MB is free and a dump is about 1.2 GB.

Then, in order:

1. Decide what happens to the real (non-demo) `BYBIT_API_KEY` and `BYBIT_SECRET_KEY` that the dossier found in both Coolify scopes, on a host that accepts root password logins. This waits on nothing else. If nothing else uses them, revoking them at Bybit is the safe end state, and removing the Coolify entries alone does not achieve it. `current.md` tells agents never to touch Bybit credentials, so this is yours to do or to authorise. Revoke the AI keys at the providers and turn off root password login over SSH; the dossier lists both as open.
2. Restore the 2026-11-03 dump locally once to prove it is usable, and put a second copy in object storage. Delete no MarketDump data on the server before that. Space can come from elsewhere first: the dossier lists 8.3 GB of local backups, some of them empty or incomplete.
3. Append a closing ledger entry: the ADR-001 stop rule applied, with the corrected numbers from section 3. Refresh `current.md` and `context.md`, which still describe a healthy system and "0 trades all-time".
4. Optional, once the dump is verified: drop the server copy of the database for the disk space. If the server stays up for TgSummary anyway, removing the Coolify resources buys nothing else.

What this loses is small. The collector's output is replaceable apart from liquidations. A restart is a Coolify deploy plus re-provisioned keys, with one caveat: the rewritten `main` has not yet deployed successfully, because today's deploy failed while the database was down and was rolled back (dossier, section 8). Bybit clears demo data after 30 days without access [R1-13], and the outcomes are already in the dump.

### B. Suspend cheaply

Keep a slimmed collector running with retention and working alerts (section 4.9). I do not recommend it, because the running base has no job: no experiment is registered, and a new family would be tested offline first. It keeps the two things that caused harm, an unattended server process and live credentials beside it.

One variant has a reason to exist: persist only the liquidation stream, the single non-replaceable feed, at 0.5% of today's volume. It is worth doing only if a liquidation-based idea is on your list. I found no evidence for one and did not look for it.

### C. Continue with a new strategy family

Under your present answers I do not recommend starting one (section 1, reason 5). If a flip condition holds, this is how the candidates rank.

- **Maker-first on the current signal: no.** It is an execution upgrade worth 4 to 5 bps for a signal that shows no gross edge (section 4.7).
- **Funding carry on BTC and ETH: no.** Measured today, it fails its bar (section 4.6). Inference: building the spot leg and hedge logic would take perhaps 30 to 50 hours for $210 to $240 a year on $10,000.
- **A wider universe for the same idea: no.** It adds about a fifth to the statistical power and adds cost (sections 4.3 and 4.7).
- **Slow trend on daily bars: the one candidate.** It is the only directional family with independent published support net of costs, and the holding period is the one change the cost table favours. Its live record since 2025 is poor in absolute terms (section 4.4). It earns one test, defined in section 7.3, and no build before that test passes.

Families I looked at and set aside:

- *Momentum across coins.* It is the design that breadth helps, and it has costed evidence through 2022 [R3-30]. Among the largest 30 coins the effect turned negative after mid-2020 [R3-14]. It needs a book of 10 to 50 longs and shorts rebalanced weekly, which is a larger build than anything here, for the same dollar ceiling.
- *Funding carry in small coins.* 7.4% gross before fees and hedge costs, with single contracts that paid out 96% (section 4.6).
- *Grid and market-making bots.* Under simple assumptions the expected return of a plain grid is essentially zero [R6-19], and no independent record of realised retail returns was found.
- *Exchange incentive programmes.* Rebates start at institutional volume [R6-15, R6-16]. Points programmes pay out unevenly: in one large airdrop the average allocation was 45 times the median [R6-18; secondary source].

### D. Pivot

None of the leftover assets earns money by itself (section 4.8), and you rejected selling the harness. What remains is a public write-up or open-sourcing of the experiment record. Inference: it would be a sound portfolio piece that confirms published results and draws a modest audience. It does not serve the purpose you named. It becomes worthwhile if a write-up is a goal in its own right, which is one of the flip conditions.

The transferable asset is the method: pre-registered bars, one variable per loop, an append-only ledger. That carries to any project. The research found nothing that makes it carry to a profitable one at this capital.

## 6. The money at this scale

What $10,000 earned or cost over a year, on the evidence gathered:

| Use | Basis | Per year on $10,000 |
|---|---|---|
| Running the project as before the park | $490 a month [ledger:660] | -$5,880 |
| 3-month T-bill, the hurdle that needs no code | 3.7% average over the last 12 months, 4.2 to 4.4% now [R2-16, R6-23] | +$370 to +$440 |
| BTC and ETH funding carry, last 12 months | 2.1 to 2.4% net [own, R2-8] | +$210 to +$240 |
| The same carry at its 2023-2025 average | 8.7% gross, 7.9% net of one round trip [R2-8; arithmetic in file R2, section 6] | +$790 |
| Professional market-neutral crypto funds | +11.70% in 2025, +4.62% in 2026 to October, net of fees [R6-2, R6-3] | +$460 to +$1,170 |
| Professional quant-directional crypto funds | -9.95% in 2025, -8.77% in 2026 to October [R6-3] | -$880 to -$1,000 |
| Slow trend, if its edge is real, at a Sharpe of 0.35 to 0.75 | inference, below | +$600 to +$1,300 |

The T-bill row is a benchmark, not a suggestion.

Inference behind the last row. One practitioner's rule of thumb for a trend system is a Sharpe of 0.35 on a single instrument and 0.61 on eight [R6-28], and BTC with ETH is little more than one instrument (section 4.3). Half the published 1.5 for BTC and ETH is 0.75, and half the median coin's 0.80 is 0.40 [R3-7, R4-48]. Excess return is the Sharpe ratio times realised volatility. The published rule targets 25% volatility and ran at 16 to 17%, because it is often flat [R3-7]. That gives 6 to 13% a year, with drawdowns of 15 to 30% to be expected along the way. The volatility target is the paper's choice; a different one scales the return and the drawdown together. A lighter 25% haircut on the published figure would put the top of the range near $1,900.

What follows from the table:

- **The lean version is not absurd per hour, if the edge is real.** Option C needs about 100 hours in its first year and about 50 a year after (section 5). The test, the build and the 90-day demo leave at most eight months of returns in that first year, so it pays $4 to $9 an hour then, and $12 to $26 an hour from the second year.
- **The edge may not be real.** Inference: I put that chance at one in four to one in three before any test, from the haircut literature and the live record since 2025. The expected value is then $150 to $400 a year, and the bad case with real money is the drawdown, not zero.
- **The old cost base cannot be carried.** One published rule of thumb is to spend no more than a third of expected pre-cost returns on costs [R6-27]. Inference: at $600 to $1,300 that is $17 to $36 a month. It covers a small server. It does not cover AI calls or a data subscription.
- **What has been spent.** $478.30 of AI calls on record, plus Santiment at $249 a month for an unrecorded number of months [DB, ledger:660]. Inference: together that is of the same order as a good year of the best row.

Whether a few hundred dollars of expected value a year is worth 100 hours is a preference, not arithmetic. Against the single purpose you named, I read it as no.

## 7. The offline tests for Option C

The task set for this research asked for a cheap offline test on existing data with a pre-registered pass bar. Two notes on "existing data" first.

- **The collected data cannot power a test of any new family.** It covers six months and two symbols with a two-month gap, and section 4.3 shows that this length cannot resolve realistic edges. Bybit's free public history is a superset: candles and funding from 2020, delisted contracts included [own, R5-4, R5-5].
- **What is reused from the project** is the method (registration before the run, one look, a frozen rule), the cost model and the public candle fetcher.

### 7.1 Carry: defined and already run

This one is a reading of published yields, so I ran it. The bar was written to a file before the data was pulled; its text is in Appendix A. Result: **FAIL** on three of four clauses (section 4.6). My prediction, written with the bar, was "lean FAIL, P(PASS) about 0.25".

Two caveats. The bar was not registered in the ledger, so by the loop's own rule it is a descriptive reading; register and re-run it if the ledger should carry the result. And its fourth clause did not name a lookback: over the last 24 months it passes, over the whole history it fails. The verdict is FAIL either way.

### 7.2 Maker-first: not worth a test now

Section 4.7 explains why. No valid test exists on the demo account or on the collected data. The valid ones, a live shadow trace or a queue-aware simulation on public order-book files, are days of work, and I am not defining them for a signal with no gross edge. A proxy on candle data is the measure the literature warns against [R1-12].

### 7.3 Slow trend: defined, not run

I did not run this. It is a result-bearing test, and the loop's rule is that the operator registers it first.

**Two rulings only you can make, to be recorded with the registration.**

1. *Is this a "genuinely different family"* in the sense of [ledger:684]? It is still trend following. It differs from the closed `daily_agreement_f0.05` arm in signal horizon (5 to 360 days against 56 hours), in exit (a trailing channel against a fixed 1.6 bracket), in cost regime (a round trip is under 3% of the typical move), and in that the rule was fixed by others.
2. *Does history count as "untouched data"?* The ledger's precedent is rows that accrue after registration [ledger:662]. This test uses existing history: untouched by the rule under test, since the rule was published before the window starts, but not fresh in the ledger's sense. The window also contains June to August 2026, where Gates B1 and B2 measured a different rule. If only forward data counts, the family cannot be tested in any useful time (section 4.3), and that is a reason to stop, not to wait.

**Rule.** The long-only Donchian ensemble of Zarattini, Pagani and Barbon, "Catching Crypto Trends", version of 2025-04-09 [R3-7], on BTC and ETH in equal risk weights. No parameter is chosen by us. As the paper specifies it (its sections 4.1 to 4.3 and 5.1; details in addendum 1 of evidence file R3):

- Nine models with lookbacks of 5, 10, 20, 30, 60, 90, 150, 250 and 360 days, all on daily closes.
- A model goes long when the close equals its n-day closing high. Its stop starts at the midpoint of the n-day closing high and low, rises when that midpoint rises, and never falls. The model goes flat when the close is at or below the stop. There is no profit target.
- While long, a model's weight is min(25% / volatility, 200%), where volatility is the annualised 90-day standard deviation of daily returns. The book holds the average of the nine weights. It resizes for volatility only when target and current allocation differ by more than 20%; signal changes trade at once.

The paper leaves four things unstated: the annualisation factor, whether the 20% band is relative or absolute, whether its 10 bps is per side or per round trip, and any execution lag. Fix each in the registration before the run and do not revisit it. I suggest 365 days, relative, per side, and fills at the signal close as the paper implies.

**Data.** For the fidelity check, CoinMarketCap daily closes, the paper's source, or another composite daily close back to 2015, named in the registration. For the out-of-sample run, Bybit public daily candles and funding history for the two perpetuals, which is what the bot would trade.

**Windows.**

- *Fidelity window:* 2015-01-01 to 2025-03-19 for BTC and 2015-08 to 2025-03-19 for ETH, the paper's samples. It is not a performance test. With the paper's own cost, the replication's Sharpe must be within 0.3 of the published 1.56 for BTC and 1.51 for ETH. If it is not, the run is INVALID: fix the code, and compute nothing on the later window until this passes.
- *Out-of-sample window:* 2025-04-10 to 2026-11-27, fixed today. It begins the day after the paper's version date and three weeks after its data ends.

**Costs, out of sample.** 15 bps a round trip, which is 5.5 bps taker and 2 bps slippage on each side, plus the funding actually paid by a long. That is deliberately above the 11.7 bps the ledger models.

**PASS requires all three, in one run:**

1. Out-of-sample Sharpe of the 50/50 book, on returns in excess of the 3-month T-bill, at least 0.5.
2. Out-of-sample maximum drawdown no more than 30%.
3. Out-of-sample net return of each of the two legs above -10%.

**FAIL** is any clause failing. The consequence is a decision rule, chosen for cheapness: do not build, and take no second look at this window with other parameters, coins or dates.

**What the test can and cannot show.** Inference: over 1.63 years an estimated Sharpe has a standard error of 0.78, so clause 1 passes about 26% of the time for a rule with no edge, 42% for a true Sharpe of 0.35, 63% for 0.75 and 74% for 1.0; the other two clauses can only lower those figures. Starting from a 30% chance that the edge is real, a PASS raises it to between 41% and 55% and a FAIL lowers it to between 13% and 25%, depending on how strong a real edge is taken to be. Those figures ignore what is already known about the window, which makes a FAIL less informative still. It is a filter that moves the odds. Section 4.3's standard of proof is out of reach for any test this short.

**What I knew when I set the bar.** BTC's broad path in the window: I pulled its hourly candles for the cost table and computed move sizes, and the evidence files report how trend products fared. I did not compute any trend rule on the window.

**My prediction: lean FAIL, P(PASS) about 0.25.** The error table alone would give about 0.4 at a 30% prior. I mark it down because trend products made little or lost over the same window (section 4.4), and because BTC fell about 30% in 2026 around a sharp third-quarter rally [R6-1, own].

**What a PASS buys, and where the path ends.** A PASS buys a 90-day forward run of the same frozen rule on the demo account, on a stack that costs only the server. That run checks the implementation, not the edge. Suggested kill criteria, to fix at registration: on any day the bot's position differs from an offline replay of the same data without a documented exchange outage; cumulative return over the 90 days differs from the replay by more than 1.5 percentage points; or a position sits without its stop for more than one cycle. After that, nothing affordable adds statistical confidence. The path ends in a judgement call on three things: a published backtest, one out-of-sample pass that leaves the edge about as likely real as not, and a demo that matches. If that could never be enough for you to risk money, do not start down it. Any step toward real money needs your explicit approval under `AGENTS.md`, and this report does not recommend one.

**Cost.** About 15 hours: 1 for data, 4 to 6 to implement the rule from the paper, 3 to 5 for the fidelity check, 1 to 2 for the ledger entries. No cash.

**Why two coins and not the paper's twenty.** The paper's headline portfolio holds the 20 most liquid coins, reselected monthly: Sharpe 1.57, CAGR 18% at 9% volatility, net of 10 bps [R3-7; addendum 2 of file R3]. Its authors call portfolios of very few assets undesirable in practice, optimal only in hindsight, and suggest 10 to 20 coins. I still specify two, because they are the bot's existing universe, fixed long before the window opened, and because a 20-coin book needs a universe selector and multi-symbol rails that do not exist. The costs are a noisier test and a flattering fidelity anchor. If you would rather test the paper's own portfolio, say so in the registration and budget about twice the hours.

## 8. Questions still open for you

1. **Would more capital follow a pass?** This is the main flip condition. Without it, the recommendation is to stop and not run the test.
2. **Do you want the answer regardless of the money?** That is the purpose flip. If so, the section 7.3 test is the cheapest honest way to get it.
3. **The two rulings in section 7.3**: whether slow trend is "genuinely different", and whether history counts as "untouched".
4. **What happens to the real Bybit keys?** Section 5, Option A, step 1.
5. **Does the server stay for TgSummary anyway?** If so, the choice between A and B is about attention and credentials, not cost.
6. **What would a real-money bar be?** The dossier asked. This research does not set one, and section 4.3 says no affordable paper run can meet a statistical one.
7. **Which venues are open to you, and how are gains taxed where you live?** Neither was researched. Both matter before the fee comparison in section 4.7 could be acted on.
8. **How much has the project cost in cash?** AI spend before 2026-05-29 and the number of Santiment months are not on record.
9. **Should the Java 21 deployment that has no ledger entry be recorded?** The dossier found it. It is hygiene, not a decision.

## 9. How this was checked, and its limits

**Adversarial review.** A separate reviewing agent, started by this session and given only the files, read the first draft against the dossier, the ledger and the evidence files, and reported checking about 170 numbers and 75 citations. It agreed with stopping the current direction and with spending none of the monthly budget. It then re-read the rewrite, and its remaining points were applied. Its findings changed this document in four ways:

- The first draft kept the slow-trend test in the headline as a restart path and argued that the money "does not work" by dividing by your full 30 hours a month. The reviewer showed that the two could not both stand. Section 1 now says not to run the test under your present answers, and section 6 gives the per-hour figures for the hours Option C actually needs.
- The test itself was weakened from "terminal" to a filter that moves the odds. A clause that could never bind was removed, the window was moved to start after the paper's version date, and the "untouched data" conflict with the ledger was named as a ruling for you.
- Three factual errors were corrected. Loss halts are not contaminated by the demo wallet's coin. The 0.50 to 0.55 "hit rates" in the ledger are win rates on 56 early trades and say nothing against a 55% bar. A valid offline maker test does exist, on public order-book data.
- Evidence I had left out was added where it cut against the conclusion: the committee's abstention contrast [ledger:623], an intraday BTC trend result [R3-13], momentum after 2020 [R3-16], and bitcoin's own returns beside the trend funds.

**Limits.**

- Six research agents read the external sources. I read their reports, not every source. Each evidence file marks what was read in the source, what is secondary, and what could not be opened. SSRN and Bloomberg blocked automated reading throughout.
- Several 2026 news items (exchange incidents, fund closures) rest on one or two press reports.
- Some figures are single snapshots: quoted spreads, venue fee pages, the Postgres column statistics.
- My own computations are simple sums and standard formulas. The reviewer reproduced the tape, regression, funding and horizon figures from my exports. The catalog statistics and API counts were not re-checked, and nobody has reviewed the code. The funding table was reproduced independently by a research agent.
- Hour estimates, the one-in-four to one-in-three prior and the pass probability are judgement.
- The slow-trend test was not run. The local dump was not restored or inspected.

## 10. Sources

**Internal.**

- `261127-context.md`: the dossier this research starts from.
- `docs/ops/loop/ledger.md`, cited as `[ledger:N]`: lines 424, 564, 581-582, 593, 595, 597, 603, 613, 621, 623, 651, 654, 660, 662, 674, 677-684.
- `docs/adr/001-system-architecture.md`, section 10.3: the stop rule.
- `strategy/src/main/kotlin/com/marketdump/strategy/RiskManagerImpl.kt:184-201`, `core/src/main/kotlin/com/marketdump/core/model/MarketEvent.kt:28-37` and `docs/ops/loop/sql/kpis.sql:74-112`.
- `[DB]`: production Postgres through `scripts/db-query.sh`, read-only, 2026-11-27. Tables and method in Appendix A.
- `[own]`: Bybit public REST (`/v5/market/kline`, `/v5/market/funding/history`, `/v5/market/instruments-info`) and FRED series DTB3, pulled 2026-11-27. Method in Appendix A.

**External, by evidence file.** Only sources cited above are listed. Each evidence file has its full list and says how each source was read.

*R1: Execution costs and maker-versus-taker economics* (`261127-evidence-r1-execution-costs.md`)

- [R1-1] Bybit help centre, Trading Fee Structure, updated 2026-11-20. https://www.bybit.com/en/help-center/article/Trading-Fee-Structure
- [R1-2] Bybit help centre, Introduction to the Market Maker Incentive Program, updated 2026-10-21. https://www.bybit.com/en/help-center/article/Introduction-to-the-Market-Maker-Incentive-Program
- [R1-3] Bybit public market-data API, queried 2026-11-27 (instruments, tickers, order book, funding history; same calls for ETHUSDT). https://api.bybit.com/v5/market/instruments-info?category=linear&symbol=BTCUSDT ; https://api.bybit.com/v5/market/orderbook?category=linear&symbol=BTCUSDT&limit=200 ; https://api.bybit.com/v5/market/tickers?category=linear ; https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT&limit=200
- [R1-5] Albers, Cucuringu, Howison, Shestopaloff, The Market Maker's Dilemma (first posted as To Make, or to Take, That Is the Question), arXiv 2502.18625, v1 2025-02-25, v2 2025-11-23. https://arxiv.org/html/2502.18625v2
- [R1-6] Gatto, Quoting the Touch Does Not Pay Its Adverse Selection, SSRN working paper 7461901, 2026; repository last pushed 2026-09-25. https://github.com/DaruFinance/crypto-adverse-selection ; https://daru.finance/research/crypto-adverse-selection
- [R1-9] The Microstructure Lab (Substack), Execution Simulation for HF Directional Alphas, 2026-09-30. https://themicrostructurelab.substack.com/p/execution-simulation-for-hf-directional
- [R1-12] Lo, MacKinlay, Zhang, Econometric Models of Limit-Order Executions, Journal of Financial Economics 65, 2002 (abstract). https://web.mit.edu/Alo/www/Papers/limit10.html
- [R1-13] Bybit help centre, Demo Trading (including the FAQ tab), updated 2026-10-30. https://www.bybit.com/en/help-center/article/Demo-Trading
- [R1-20] MEXC, Fee overview, Futures tab (USDT-M), read 2026-11-27. https://www.mexc.com/fee
- [R1-23] Lighter documentation, Trading Fees, undated, read 2026-11-27. https://docs.lighter.xyz/trading/trading-fees
- [R1-25] Public order-book endpoints, sampled 2026-11-27. https://fapi.binance.com/fapi/v1/depth?symbol=BTCUSDT ; https://www.okx.com/api/v5/market/books?instId=BTC-USDT-SWAP ; https://api.bitget.com/api/v2/mix/market/merge-depth?productType=USDT-FUTURES&symbol=BTCUSDT ; https://contract.mexc.com/api/v1/contract/depth/BTC_USDT ; https://api.hyperliquid.xyz/info (l2Book) ; https://indexer.dydx.trade/v4/orderbooks/perpetualMarket/BTC-USD ; https://api.prod.paradex.trade/v1/orderbook/BTC-USD-PERP/interactive ; https://api.prod.paradex.trade/v1/markets/summary?market=BTC-USD-PERP ; https://mainnet.zklighter.elliot.ai/api/v1/orderBookOrders?market_id=1

*R2: Funding and basis carry* (`261127-evidence-r2-carry.md`)

- [R2-8] Bybit API, funding history (7,314 BTCUSDT and 6,685 ETHUSDT records). https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT
- [R2-11] He, Manela, Ross, von Wachter, Fundamentals of Perpetual Futures, arXiv 2212.06888 v7, 2026-09-17 (Tables 3, 5, 7, 8). https://arxiv.org/html/2212.06888v7
- [R2-13] Christin, Routledge, Soska, Zetlin-Jones, The Crypto Carry Trade, 2022-08-01 (Tables 3 and 4). https://www.andrew.cmu.edu/user/azj/files/CarryTrade.v1.0.pdf
- [R2-14] Borri, Liu, Tsyvinski, Wu, Cryptocurrency as an Investable Asset Class: Coming of Age, arXiv 2510.14435 v4, 2026-03-21 (section 3.6). https://arxiv.org/html/2510.14435v4
- [R2-15] DefiLlama yields API, Ethena sUSDe pool, daily APY and value locked from 2024-02-16. https://yields.llama.fi/chart/66985a81-9c51-46ca-9977-42b4fe7bc6df
- [R2-16] FRED, 3-Month Treasury Bill Secondary Market Rate (DTB3, discount basis), to 2026-11-24. https://fred.stlouisfed.org/graph/fredgraph.csv?id=DTB3&cosd=2024-01-01&coed=2026-11-27
- [R2-22] Glassnode, Paid to Wait (The Week Onchain, week 30), 2026-07-29. https://research.glassnode.com/the-week-onchain-week-30-2026/
- [R2-24] Fortune, FTX bankruptcy repayments, 2025-02-19. https://fortune.com/crypto/2025/02/19/ftx-bankruptcy-repayments-sam-bankman-fried-crypto-fraction-john-ray/
- [R2-26] Crypto Briefing, Bitget pauses withdrawals after $387.5M hack, 2026-09-25. https://cryptobriefing.com/bitget-pauses-withdrawals-351-million-hack/
- [R2-27] Bloomberg via Insurance Journal, Suspected Billion-Dollar Binance Hack Sends Fear Through Crypto, 2026-10-30. https://www.insurancejournal.com/news/national/2026/10/30/890876.htm
- [R2-30] FTI Consulting, The Crypto Crash of October 2025: When Leverage Met Liquidity, 2025-12-24. https://www.fticonsulting.com/en/germany/insights/articles/crypto-crash-october-2025-leverage-met-liquidity
- [R2-40] Bybit Help Center, Demo Trading FAQ, updated 2026-10-30. https://www.bybit.com/en/help-center/article/FAQ-Demo-Trading

*R3: Trend, momentum and breadth* (`261127-evidence-r3-trend.md`)

- [R3-4] Rozario, Holt, West, Ng, "A Decade of Evidence of Trend Following Investing in Cryptocurrencies", arXiv 2009.12155, 2020-09. https://ar5iv.labs.arxiv.org/html/2009.12155
- [R3-6] Beluska (Quantpedia), "Revisiting Trend-following and Mean-reversion Strategies in Bitcoin", 2024-09-12. https://quantpedia.com/revisiting-trend-following-and-mean-reversion-strategies-in-bitcoin/
- [R3-7] Zarattini, Pagani, Barbon, "Catching Crypto Trends", version 2025-04-09 (Swiss Finance Institute Research Paper 25-80). https://concretumgroup.com/wp-content/uploads/2026/02/Catching-Crypto-Trends.pdf
- [R3-10] Baquero, "Bitcoin Price Prediction: Peer-Reviewed Evidence and Social Media Discourse", arXiv 2606.00071, 2026-05-20. https://arxiv.org/html/2606.00071
- [R3-11] Fischer, Krauss, Deinert, "Statistical Arbitrage in Cryptocurrency Markets", Journal of Risk and Financial Management 12(1), 2019-02-13. https://www.mdpi.com/1911-8074/12/1/31
- [R3-12] Bui, Nguyen, "Systematic Trend-Following with Adaptive Portfolio Construction", arXiv 2602.11708, 2026-02-12. Not peer reviewed. https://arxiv.org/html/2602.11708v1
- [R3-13] Pagani (Concretum Group), "Seasonality in Bitcoin Intraday Trend Trading", 2026 (page shows no date). https://concretumgroup.com/seasonality-in-bitcoin-intraday-trend-trading/
- [R3-14] Grobys, Kolari, Sandretto, Shahzad, Aijo, "Cryptocurrency momentum has (not) its moments", Financial Markets and Portfolio Management 39, 2025-03-27. https://link.springer.com/article/10.1007/s11408-025-00474-9
- [R3-16] Borri, Liu, Tsyvinski, Wu, "Cryptocurrency as an Investable Asset Class: Coming of Age", arXiv 2510.14435v3, 2026-02-06. https://arxiv.org/html/2510.14435v3
- [R3-17] Galaxy VisionTrack Crypto Hedge Fund Indices, as of 2026-10. https://visiontrack.galaxy.com/indices ; methodology https://visiontrack.galaxy.com/methodology
- [R3-18] Global X Bitcoin Trend Strategy ETF, summary prospectus, 2026-03-01 (SEC). https://www.sec.gov/Archives/edgar/data/1432353/000143235326000251/a497kbitcointrendstrategy.htm
- [R3-19] Global X, "Global X Announces Fund Liquidations", 2026-09-16. https://markets.financialcontent.com/spoke/article/bizwire-2026-9-16-global-x-announces-fund-liquidations ; fund status https://stockanalysis.com/etf/btrn/
- [R3-20] Coinbase public price API, BTC-USD reference price at 00:00 UTC: 2024-03-21 67,859; 2025-10-01 114,068; 2026-01-01 87,498; 2026-10-01 83,556. https://api.coinbase.com/v2/prices/BTC-USD/spot?date=2024-03-21 (same path for the other dates)
- [R3-21] Bitwise, BITC fund page, performance as of 2026-09-30, holdings 2026-11-25. https://www.bitwiseetfs.com/systematic-active/bitc ; strategy announcement 2024-12-03 https://bitwiseinvestments.com/newsroom/bitwise-debuts-momentum-based-trendwise-strategies-in-three-crypto-futures-etfs
- [R3-23] The Block, "The Funding: What has changed for crypto hedge funds since last October's crash?", 2026-10-06. https://www.theblock.co/newsletters/the-funding/2026-10-06-crypto-hedge-funds-performance-417863
- [R3-24] Cambridge Associates, "Does Trend-Following's Recent Struggle Signal That the Strategy Is Structurally Broken?", 2025-08-19. https://www.cambridgeassociates.com/insight/does-trend-followings-recent-struggle-signal-that-the-strategy-is-structurally-broken/
- [R3-26] Rzym, Abou Zeid (Man Group), "In Crypto We Trend", 2024-12-19. https://www.man.com/insights/in-crypto-we-trend
- [R3-27] Norland (CME Group), "Can Crypto World Break Free From Bitcoin's Undertow?", 2026-02-11. https://www.cmegroup.com/insights/economic-research/2026/can-crypto-world-break-free-from-bitcoins-undertow.html
- [R3-28] cryptoticker.io via CoinStats, "Correlation in a Crypto Portfolio: Why Ten Coins Are Not Diversification", 2026-09-22. https://coinstats.app/news/45a8b027855740a90c13d5e9f2b399f22953d7571bf6553e4c5b104b8bb23108_Correlation-in-a-Crypto-Portfolio-Why-Ten-Coins-Are-Not-Diversification
- [R3-29] Liu, Tsyvinski, Wu, "Common Risk Factors in Cryptocurrency", NBER WP 25882, 2019-05 (Journal of Finance, 2022). https://www.nber.org/papers/w25882.pdf
- [R3-30] Fieberg, Liedtke, Poddig, Walker, Zaremba, "A Trend Factor for the Cross-Section of Cryptocurrency Returns", Journal of Financial and Quantitative Analysis 60(7), online 2025-07-15. https://www.cambridge.org/core/services/aop-cambridge-core/content/view/S0022109024000747
- [R3-32] Bybit public market-data API, all linear tickers, snapshot 2026-11-27 13:19 UTC (846 USDT contracts; spreads and medians computed by me). https://api.bybit.com/v5/market/tickers?category=linear

*R4: LLM trading, retail base rates, backtest haircuts* (`261127-evidence-r4-llm-and-base-rates.md`)

- [R4-3] Forklog, Four out of six AI models suffer losses in trading tournament, 2025-11-04. https://forklog.com/en/four-out-of-six-ai-models-suffer-losses-in-trading-tournament/
- [R4-6] tradingagentstack.com, Alpha Arena results recomputed from Hyperliquid data, 2026-10-29. https://tradingagentstack.com/alpha-arena-results/
- [R4-7] Alpha Arena leaderboard, Season 1.5 aggregate index, read 2026-11-27. https://www.alphaarena.ai/leaderboard
- [R4-16] Fan et al., AI-Trader, arXiv 2512.10971, 2025-12-01. https://arxiv.org/html/2512.10971v1
- [R4-17] Qian et al., When Agents Trade (Agent Market Arena), arXiv 2510.11695 v2, 2025-10-30. https://arxiv.org/html/2510.11695v2
- [R4-21] Xia et al., Agentic Trading (survey), arXiv 2605.19337, 2026-05-19. https://arxiv.org/html/2605.19337v1
- [R4-23] Kim, Garg, Peng, Garg, Correlated Errors in Large Language Models, arXiv 2506.07962, 2025-06-09, ICML 2025. https://arxiv.org/html/2506.07962v1
- [R4-25] Spiro, The Oracle's Fingerprint, arXiv 2605.00844, 2026-04-07. https://arxiv.org/html/2605.00844
- [R4-29] Lopez-Lira, Tang, Can ChatGPT Forecast Stock Price Movements?, arXiv 2304.07619 v6, 2025-10-28. https://arxiv.org/html/2304.07619v6
- [R4-30] Fiszeder, Orzeszko, Pietrzyk, News sentiment analysis using ChatGPT for Bitcoin price dynamics, Journal of Big Data 13:106, 2026-04-30. https://link.springer.com/article/10.1186/s40537-026-01392-x
- [R4-34] Barber, Lee, Liu, Odean, The cross-section of speculator skill: Evidence from day trading, Journal of Financial Markets 18, 2014 (abstract). https://ideas.repec.org/a/eee/finmar/v18y2014icp1-24.html
- [R4-35] Chague, De-Losso, Giovannetti, Day trading for a living?, FGV EESP working paper 525, 2020 (abstract). https://ideas.repec.org/p/fgv/eesptd/525.html
- [R4-42] SEBI, press release 37/2024 on FY22-FY24 losses, 2024-09-23. https://www.sebi.gov.in/media-and-notifications/press-releases/sep-2024/updated-sebi-study-reveals-93-of-individual-traders-incurred-losses-in-equity-fando-between-fy22-and-fy24-aggregate-losses-exceed-1-8-lakh-crores-over-three-years_86906.html
- [R4-43] SEBI, Profitability of Individual Traders in the Equity Derivatives Segment (FY25-FY26), Aug 2026 (PDF). https://www.sebi.gov.in/sebi_data/attachdocs/aug-2026/1787233506209.pdf
- [R4-44] Jia, Moallemi, Wang, Zeng, Who Loses and Why? Market Microstructure of Perpetual Futures (extended abstract), AFT 2026, 2026-10-02 (PDF). https://drops.dagstuhl.de/storage/00lipics/lipics-vol395-aft2026/LIPIcs.AFT.2026.36/LIPIcs.AFT.2026.36.pdf
- [R4-46] Wiecki, Campbell, Lent, Stauth, All that glitters is not gold, 2016-03-09 (PDF copy of SSRN 2745220). https://c.mql5.com/forextsd/forum/208/All%20that%20Glitters%20Is%20Not%20Gold%20-%20Comparing%20Backtest%20and%20Out-of-Sample%20Performance%20on%20a%20Large%20Cohort%20o.pdf ; abstract also at https://quantpedia.com/quantopians-academic-paper-about-in-vs-out-of-sample-performance-of-trading-alg/
- [R4-47] Harvey, Liu, Zhu, ...and the Cross-Section of Expected Returns, NBER w20592, Oct 2014; RFS 2016 (abstract). https://www.nber.org/papers/w20592
- [R4-48] Harvey, Liu, Backtesting, Journal of Portfolio Management, Fall 2015 (PDF). https://people.duke.edu/~charvey/Research/Published_Papers/P120_Backtesting.PDF
- [R4-54] McLean, Pontiff, Does Academic Research Destroy Stock Return Predictability?, Journal of Finance 71(1), Feb 2016 (PDF copy). https://gwern.net/doc/economics/2016-mclean.pdf
- [R4-55] Falck, Rej, Thesmar, Why and how systematic strategies decay, arXiv 2105.01380, 2021-05-04 (PDF). https://arxiv.org/pdf/2105.01380

*R5: Leftover assets and cheap operations* (`261127-evidence-r5-assets-and-ops.md`)

- [R5-1] https://public.bybit.com/ and https://public.bybit.com/trading/BTCUSDT/ , /trading/ETHUSDT/ - directory listings; latest file dated 2026-11-25; sizes from the HTTP headers of BTCUSDT2026-06-15.csv.gz and BTCUSDT2026-11-25.csv.gz.
- [R5-2] https://www.bybit.com/en/derivative-activity/history-data - page and its list-products and list-files responses (https://www.bybit.com/x-api/quote/public/support/download/list-products); undated.
- [R5-4] https://bybit-exchange.github.io/docs/v5/market/kline - undated.
- [R5-5] https://bybit-exchange.github.io/docs/v5/market/history-fund-rate - undated.
- [R5-6] https://bybit-exchange.github.io/docs/v5/market/open-interest - undated.
- [R5-9] https://bybit-exchange.github.io/docs/v5/websocket/public/all-liquidation - undated.
- [R5-16] https://docs.tardis.dev/historical-data-details/bybit - undated.
- [R5-17] https://tardis.dev/ - pricing section, undated.
- [R5-23] https://huggingface.co/datasets/ochinimus/crypto-liquidation-ticks - dataset card; data to 2026-08-06.
- [R5-24] https://api.github.com/repos/freqtrade/freqtrade (same endpoint for hummingbot/hummingbot, nautechsystems/nautilus_trader, jesse-ai/jesse, polakowo/vectorbt, ccxt/ccxt, knowm/XChange, ta4j/ta4j, cassandre-tech/cassandre-trading-bot, neurallayer/roboquant, bybit-exchange/bybit-java-api, TauricResearch/TradingAgents, virattt/ai-hedge-fund, HKUDS/AI-Trader, NoFxAiOS/nofx, ulab-uiuc/live-trade-bench) and https://api.github.com/search/repositories?q=llm+trading+negative+result (also q=FINSABER) - 2026-11-27.
- [R5-25] https://www.freqtrade.io/en/stable/exchanges/ - undated.
- [R5-31] https://nautilustrader.io/docs/latest/concepts/backtesting/trade-execution/ - undated.
- [R5-40] https://arxiv.org/abs/2505.07078 - submitted 2025-05-11, v6 2026-06-26.
- [R5-46] https://arxiv.org/html/2605.16895v1 - submitted 2026-05-16.
- [R5-47] https://arxiv.org/abs/2506.07962 - submitted 2025-06-09.
- [R5-48] https://hn.algolia.com/api/v1/search?query=LLM+trading&tags=story and https://hn.algolia.com/api/v1/items/49605822 (also items 40493026, 49330386, 45625608) - 2026-11-27.
- [R5-52] https://huggingface.co/api/datasets?search=alpha+arena (also search=forecastbench) and https://huggingface.co/datasets/layer3xyz/arena-alpha-paired-decisions-v0 - 2026-11-27.
- [R5-53] https://healthchecks.io/pricing/ - undated.
- [R5-58] https://coolify.io/docs/core/notifications/overview - undated.
- [R5-59] https://coolify.io/docs/core/notifications/events - undated.
- [R5-60] https://raw.githubusercontent.com/coollabsio/coolify/main/database/migrations/2024_10_22_105745_add_server_disk_usage_threshold.php (also 2024_12_17_140637_add_server_disk_usage_check_frequency_to_server_settings_table.php and 2026_09_29_082403_add_disk_usage_notification_interval_to_server_settings_table.php) - main branch, last push 2026-11-26.
- [R5-63] https://healthchecks.io/docs/bash/ - undated.
- [R5-64] https://www.postgresql.org/docs/current/ddl-partitioning.html - current release docs.
- [R5-69] https://www.backblaze.com/cloud-storage/pricing - undated.
- [R5-71] https://developers.cloudflare.com/r2/pricing/ - modified 2026-10-30.
- [R5-73] https://www.hetzner.com/cloud/cost-optimized/ - undated.
- [R5-74] https://www.hetzner.com/cloud/regular-performance/ - undated.
- [R5-75] https://contabo.com/en/vps/ - undated.

*R6: Small-account economics* (`261127-evidence-r6-small-account.md`)

- [R6-1] Bybit public API v5, queried 2026-11-27: https://api.bybit.com/v5/market/tickers?category=linear ; https://api.bybit.com/v5/market/instruments-info?category=linear&limit=1000 ; https://api.bybit.com/v5/market/funding/history?category=linear&symbol=BTCUSDT&limit=200 ; https://api.bybit.com/v5/market/kline?category=linear&symbol=BTCUSDT&interval=D&limit=1000 ; https://api.bybit.com/v5/earn/product?category=FlexibleSaving&coin=USDT
- [R6-2] Galaxy VisionTrack, index methodology, opened 2026-11-27. https://visiontrack.galaxy.com/methodology
- [R6-3] Galaxy VisionTrack, Crypto Hedge Fund Indices, "as of October 2026", opened 2026-11-27. https://visiontrack.galaxy.com/indices/
- [R6-13] Zhivkov, "The Two-Tiered Structure of Cryptocurrency Funding Rate Markets", Mathematics 14(2), 346, 2026-01-20. https://www.mdpi.com/2227-7390/14/2/346
- [R6-15] Bybit Help Center, "Introduction to the Market Maker Incentive Program", updated 2026-10-21. https://www.bybit.com/en/help-center/article/Introduction-to-the-Market-Maker-Incentive-Program
- [R6-16] Hyperliquid docs, "Fees" and "Error responses", opened 2026-11-27. https://hyperliquid.gitbook.io/hyperliquid-docs/trading/fees ; https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/error-responses
- [R6-18] ChainCatcher (Foresight News reprint of ASXN data), "Overview of HYPE airdrop data", 2024-12-02. https://chaincatcher.com/en/article/2154620
- [R6-19] Chen, Chen, Jang, "Dynamic Grid Trading Strategy: From Zero Expectation to Market Outperformance", arXiv 2506.11921, 2025-06-13. https://arxiv.org/abs/2506.11921
- [R6-23] FRED, DGS3MO (updated 2026-11-25) and TB3MS (monthly, to 2026-10). https://fred.stlouisfed.org/series/DGS3MO ; https://fred.stlouisfed.org/data/TB3MS.txt
- [R6-27] Rob Carver, "How fast should we trade?", 2020-04-02. https://qoppac.blogspot.com/2020/04/how-fast-should-we-trade.html
- [R6-28] Rob Carver, "Diversification and small account size", 2016-03-09. https://qoppac.blogspot.com/2016/03/diversification-and-small-account-size.html
- [R6-32] FTI Consulting, "The Crypto Crash of October 2025: When Leverage Met Liquidity", 2025-12-24. https://www.fticonsulting.com/insights/articles/crypto-crash-october-2025-leverage-met-liquidity

## Appendix A. Method and own computations

**Database reads (production, read-only, small tables only).** `decision_outcomes` joined to `decisions` (190 rows), `ai_call_audits` (4,173 rows, aggregates), counts of `decisions`, `non_actions`, `analysis_results`, `direction_evaluations`, and the catalog views `pg_stats` and `pg_class` for `market_events`. No query scanned `market_events`.

**Tape statistics.** Per-trade `pnl_percent`: mean -0.1445%, sample standard deviation 1.5013%, n = 190, so the standard error is 0.1089% and t = -1.33. By UTC day: 55 days, t = -1.09, a variance inflation of (1.33 / 1.09)^2 = 1.48. Wilson interval for 72 wins of 190: 31.3% to 45.0%. Average take-profit exit +1.668% (72 trades), average stop-loss exit -1.244% (117 trades), one exit of unknown reason at -1.953%. Breakeven win rate 1.244 / (1.244 + 1.668) = 42.7%. Random-walk hit rate: add back 0.11% of fees to each side, giving distances of 1.778% and 1.134%, so 1.134 / 2.912 = 38.9%; the nominal 1.6 bracket gives 1 / 2.6 = 38.5%. A driftless price through a bracket has zero gross expectancy, so the coin flip's net result is the fee: 0.3895 x 1.668 - 0.6105 x 1.244 = -0.110%. Largest peak-to-trough fall of cumulative `pnlAbsolute`: $2,553.60, from +$1,184.18 on 2026-06-05 to -$1,369.42 at the last trade.

**Equity regression.** For the 90 closes on BTCUSDT, equity at close minus cumulative `pnlAbsolute`, regressed on the trade's exit price: slope 1.04, intercept 99,674, R2 0.9935.

**Power.** n = ((1.645 + 0.842) x 150 / edge in bps)^2 x 1.48, at 3.36 trades a day (190 trades in 56.6 days). Gate arithmetic: outcomes of +1.6R with probability 0.385 and -1R otherwise have variance 1.60, standard deviation 1.265R; with 30 trades the standard error is 0.231R. A one-sided 95% bound above zero needs a mean of 0.38R (win rate 53.1%), and a true mean of 0.1R clears it with probability 11%. A two-sided bound needs 0.45R (55.9%) and is cleared with probability 6%.

**Cost against horizon.** Bybit public hourly candles, BTCUSDT and ETHUSDT linear, 2023-11-27 to 2026-11-27 (26,318 bars each). Mean absolute log return over non-overlapping windows of 2, 4, 12, 24, 72, 168 and 720 hours. ETH moves are about 1.4 times BTC's at every horizon. At a 15 bps round trip the accuracy column reads 66, 61, 56, 54, 52.5, 51.6 and 50.7%.

**Funding carry.** Bybit public funding history: 7,314 settlements for BTCUSDT from 2020-03-25 and 6,685 for ETHUSDT from 2020-10-21, all 8 hours apart. Annualised funding is the plain sum of rates in a window divided by its length in years. Net return on capital is (gross - 0.36%) / 1.1, where 0.36% is one round trip a year: two spot legs at 10 bps, two perpetual legs at 5.5 bps and about 5 bps of slippage. T-bill: FRED series DTB3, averaged over the same window. The bar, as written before the pull:

> PASS only if ALL hold, for BTC and ETH averaged 50/50: (a) trailing-12-month net return on capital >= average 3-month T-bill yield over the same window + 3.0 pp; (b) same for trailing 24 months; (c) share of funding intervals with negative funding <= 25% in the trailing 12 months; (d) no trailing 90-day window with net return (not annualised) below -0.5%. Otherwise FAIL. Prediction (before measuring): lean FAIL, P(PASS) about 0.25.

Result: (a) 2.07% against a required 6.73%; (b) 3.75% against 6.93%; (c) 28.4%; (d) the worst 90-day funding sum in the last 24 months was -0.03% for BTC and +0.08% for ETH, which passes, and over the whole history -0.77% for BTC (to 2023-01-20) and -1.70% for ETH (to 2022-11-16), which fails.

**Slow-trend test error rates.** The out-of-sample window is 1.63 years, so an estimated Sharpe has a standard error of 0.78. P(estimate >= 0.5) is 26% at a true Sharpe of 0, 42% at 0.35, 63% at 0.75 and 74% at 1.0. With a prior of 0.3 on a real edge, the posterior after a pass is 0.41, 0.51 or 0.55 if a real edge means a Sharpe of 0.35, 0.75 or 1.0, and after a fail 0.25, 0.18 or 0.13.

**Bybit public API, 2026-11-27.** 839 trading USDT linear perpetuals and 320 closed ones. Candles for delisted contracts are still served: FTTUSDT, SRMUSDT and LUNA2USDT returned 2022 data. Tick size 0.10 for BTCUSDT and 0.01 for ETHUSDT; minimum order 0.001 BTC and 0.01 ETH; funding every 8 hours.

**Research threads.** Six agents, one question each: execution costs (R1), carry (R2), trend and breadth (R3), LLM trading and base rates (R4), assets and operations (R5), small-account economics (R6). Each was told to open every source it cites and to tag findings as verified, unverified or inference. Their reports are the evidence files in this folder, as delivered; any `/private/tmp` path inside them pointed at this session's scratch space.
