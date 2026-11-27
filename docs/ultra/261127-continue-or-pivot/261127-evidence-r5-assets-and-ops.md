# R5 - Leftover assets and cheap operations: evidence

Sources read 2026-11-27; page dates are in the source list. Tags: VERIFIED (read in the source), UNVERIFIED (snippet or secondary only), INFERENCE (my reasoning from verified facts). Hetzner and Contabo prices exclude VAT.

## 1. Replacement value of the market data

Everything in the 41M-event table except the roughly 200k liquidation events can be re-downloaded free from Bybit for the whole capture period, including the two-month gap: price and volume at finer granularity, funding and open interest at coarser granularity. The liquidation events have no free archive. (INFERENCE from the rows below.)

| Bybit data | Free source | Evidence | Tag |
|---|---|---|---|
| Trades | public.bybit.com/trading/ | Daily csv.gz per symbol. BTCUSDT 2020-03-25 to 2026-11-25; ETHUSDT from 2020-10-21. A BTCUSDT day was 68 MB (2026-06-15) and 155 MB (2026-11-25) gzipped | VERIFIED [1] |
| Order book | bybit.com history-data page | BTCUSDT contract files from 2023-01-18, 270 to 340 MB zipped per day now. Depth cut "from level 500 @ 100 ms to level 200 @ 100 ms", announced 2025-08-21. Also trades and index, mark and premium-index klines; no ticker, funding, open-interest or liquidation files | VERIFIED [2][3] |
| Klines | /v5/market/kline | 1 minute to 1 month, 1,000 rows per call; a live call returned 1-minute candles for 2020-03-25 | VERIFIED [4][8] |
| Funding | /v5/market/funding/history | One rate per funding timestamp, 200 per call; a live call returned 2020-03-26 | VERIFIED [5][8] |
| Open interest | /v5/market/open-interest | 5min to 1d, 200 per call; a live call returned 5-minute rows for 2021-01-01 | VERIFIED [6][8] |
| Long-short ratio | /v5/market/account-ratio | 5min to 1d, 500 per call; "The earliest query start time is July 20, 2020" | VERIFIED [7] |
| Liquidations | WebSocket allLiquidation only | 500 ms push of "all liquidations that occur on Bybit", added 2025-02-20 (the old topic "only pushes 1 liquidation per second"). Its docs page names no REST history endpoint | VERIFIED [9][10] |

Mapping (INFERENCE): ticker rows (61%) are replaceable, because trades and 1-minute klines reproduce price and volume at finer grain than the 100 ms ticker feed [11]. Funding and open-interest rows (38%) are replaceable as per-interval funding rates and 5-minute open interest; finer open interest and intra-interval funding values are not offered as history. Liquidations (0.5%) are not replaceable free at event level.

Binance (data.binance.vision): USD-M folders include aggTrades, trades, klines (the README lists 1s to 1mo), bookDepth, bookTicker, metrics (BTCUSDT from 2020-09-01) and monthly fundingRate. The liquidationSnapshot folder is empty; a maintainer wrote on 2026-10-06 that "liquidationSnapshot is no longer provided on data.binance.vision". REST open-interest history: "Only the data of the latest 1 month is available". VERIFIED [12][13][14][15].

Liquidation history elsewhere:

| Source | What it has | Price | Tag |
|---|---|---|---|
| Tardis.dev | Bybit allLiquidation "available since 2025-02-25" | Perpetuals plan per month: Solo $700, Academic $350 (quarterly or yearly billing only), Professional $1,000, Business $3,000. "we don't sell single instruments or date ranges". First day of each month free | VERIFIED [16][17][18] |
| CoinGlass API | Interval aggregates, not events | $35, $95, $379 or $879 per month. The $35 plan gets nothing finer than 4-hour bars (180 days); 1-minute bars reach back 6 and 12 days on the $379 and $879 plans | VERIFIED [19] |
| Coinalyze API | Aggregated liquidation history | "The API is free"; "We keep only between 1500 and 2000 datapoints for intraday timeframe" | VERIFIED [20] |
| Kaiko, Amberdata | Coverage not checked | No public price: Kaiko "creates custom data plans for our enterprise clients". amberdata.io/pricing redirects to Kaiko's notice of "the acquisition of Amberdata" | VERIFIED [21][22] |
| Hugging Face community set | 346,269 Bybit liquidation rows, 2026-07-08 to 2026-08-06, CC BY 4.0 | Free | VERIFIED [23] |

## 2. Custom pipeline: differentiated or commodity

Stars and last push come from the GitHub API [24]. All rows VERIFIED.

| Project | Stars, last push, licence | Bybit, backtest, paper mode, maker fills |
|---|---|---|
| Freqtrade | 57,324; 2026-11-27; GPL-3.0 | Bybit spot, isolated futures and demo mode. Backtest: "All orders are filled at the requested price (no slippage) as long as the price is within the candle's high/low range". Dry-run: "Limit orders fill once the price reaches the defined level" [25][26][27] |
| Hummingbot | 21,415; 2026-11-27; Apache-2.0 | Bybit spot and perpetual connectors, perpetual testnet. Paper-trade mode exists; its page does not say how fills are simulated [28][29] |
| NautilusTrader | 31,859; 2026-11-27; LGPL-3.0 | Bybit spot, linear, inverse, options; demo and testnet. "Set queue_position=True with trade_execution=True to track displayed quantity ahead of each LIMIT order", also in sandbox paper trading [30][31] |
| Jesse | 8,840; 2026-11-23; MIT | Bybit perpetuals and spot. Backtesting free; live and paper trading need a lifetime licence listed at $899 to $1,599 [32][33][34] |
| vectorbt | 9,965; 2026-11-11; Apache 2.0 with Commons Clause | "Python toolkit for trading research"; no order execution described; PRO is paid [35] |
| CCXT | 45,004; 2026-11-27; MIT | Connectivity only: 105 exchanges, Bybit certified, REST and WebSocket, eight languages including Java [36] |
| JVM and Kotlin | See right | XChange 4,101 (Java, 60+ exchanges, Bybit REST and streaming modules); ta4j 2,540; Cassandre 662 (last push 2025-03-01); roboquant 472 (Kotlin; integrates Alpaca and Interactive Brokers, not Bybit); official bybit-java-api 43 [24][37][38] |

INFERENCE: Bybit ingestion, demo-account execution, dry-run and candle backtests are commodity in Python and Rust, and queue-aware maker simulation exists in NautilusTrader. I found no JVM or Kotlin project with comparable Bybit trading coverage.

## 3. Non-product uses

### (a) Audience and novelty of a negative result

Already published (VERIFIED unless marked):

- StockBench (2025-10): "most models struggle to outperform the simple buy-and-hold baseline" [39].
- FINSABER (KDD 2026, oral): "previously reported LLM advantages deteriorate significantly under broader cross-section and over a longer-term evaluation" [40].
- Live benchmarks: LiveTradeBench ran "50-day live evaluations of 21 LLMs" and found "high LMArena scores do not imply superior trading outcomes" [41]. Agent Market Arena (crypto and stocks) found "model backbones contribute less to outcome variation" [42]. AI-Trader found "general intelligence does not automatically translate to effective trading capability" [43].
- Alpha Arena season 1 (ended 2025-11-03): six LLMs with $10,000 each traded crypto; four ended in loss [44]. An independent analysis: "a PnL as good as the best model was expected to happen in about 10% of cases" under random trading [45].
- The Alpha Illusion (2026-05-16): "multi-agent agreement is therefore a poor proxy for independent expert agreement"; its item P6 asks for single-agent baselines and disagreement measures; "short-window Sharpe estimates carry substantial uncertainty" [46].
- Correlated Errors in Large Language Models (ICML 2025): "models agree 60% of the time when both models err" [47].
- FinArena: no trading benchmark of that name found (a snippet describes a human-agent forecasting framework). UNVERIFIED.

INFERENCE: both headline findings (LLM agents do not beat simple rules; LLM committees are not independent votes) are already in print. A pre-registered live crypto-perpetual log with measured pairwise kappa and counterfactually scored rejections is the kind of evidence [46] asks for; it would confirm the literature, not overturn it, and 190 trades is a short window by the standard of [46].

Reception of comparables (VERIFIED [24][48]):

| Item | Reception |
|---|---|
| LLM trading frameworks, GitHub stars | TradingAgents 123,895; ai-hedge-fund 64,870; AI-Trader 23,401; nofx 13,355 |
| Benchmark and negative-result repositories | live-trade-bench 170; FINSABER 155. A GitHub search for "llm trading negative result" returns 10 repositories; the top one has 2 stars |
| Hacker News, points and comments | TradingAgents repo 120 and 81 (2026-09-08). "I spent a year and $5,700 to see if ChatGPT can beat the market" 39 and 42 (2024-05-27). "LLMs each trading $100K vs. a frozen rulebook - the rulebook leads" 12 and 3 (2026-08-17). Three Alpha Arena submissions: 1 to 2 points each |

### (b) Uses for about 4,000 audited calls with outcomes

- ForecastBench is "Open to public submissions" but, like Prophet Arena [51], uses only live questions: those "about future events that have no known answer at the time of submission"; its forecast sets are downloadable and the site is licensed CC BY-SA 4.0. VERIFIED [49][50]. INFERENCE: a log with known outcomes cannot be entered; it could only be released as a dataset.
- Comparable released datasets draw little use. layer3xyz/arena-alpha-paired-decisions-v0 (746 LLM trading decisions, 8 models, CC BY 4.0) shows 194 downloads and 0 likes; forecastbench-datasets shows 6,872 downloads and 8 likes (Hugging Face API "downloads" field). VERIFIED [52].
- Items P1 (point-in-time testing) and P4 (confidence calibration) in [46] are analyses a timestamped call log with outcomes supports. INFERENCE.

## 4. Stopping a silent outage

| Service | Free tier | First paid step | Tag |
|---|---|---|---|
| healthchecks.io | 20 jobs. "It raises an alert as soon as a ping does not arrive on time." Open source, self-hostable | Business $20/mo, 100 jobs | VERIFIED [53][54] |
| UptimeRobot | 50 monitors at a 5-minute interval; heartbeat monitoring not included | Solo from EUR 10/mo adds heartbeats | VERIFIED [55] |
| Cronitor | 5 monitors, 1 user, email and Slack alerts | $2/mo per monitor plus $5/mo per user | VERIFIED [56] |
| Better Stack | "10 monitors & heartbeats", Slack and e-mail alerts | Responder licence $34/mo | VERIFIED [57] |

Coolify notifications:

- Channels: Email, Discord, Telegram, Slack or Mattermost, Pushover, Webhook, set per team. A notification needs "An enabled channel with valid connection details" plus a selected event. VERIFIED [58].
- Events include "Disk usage warning" ("Server disk usage exceeds the threshold configured for that server") and "Server unreachable". VERIFIED [59].
- Defaults in the source code: threshold 80, check schedule '0 23 * * *' (once a day), repeat interval 24 hours. VERIFIED [60]. The installed version may differ.
- Docker cleanup defaults to "Keep unused volumes" [61]; built-in monitoring "is not a complete external observability system" [62]. VERIFIED.
- INFERENCE: with no channel enabled the disk event has no destination; cleanup does not reclaim database growth; and a Coolify instance on the same single VPS cannot report that its own host is full or down. No Coolify page describes the disk-full case.

Disk alerting: healthchecks.io documents appending "/fail or /{exit-status}" to the ping URL from a cron shell script. VERIFIED [63]. INFERENCE: a cron job that tests df and pings with its exit status reports both a filling disk (fail ping) and a dead host (missing ping) within the free tier.

## 5. Keeping or archiving the data

- Postgres partitioning: "Dropping an individual partition using DROP TABLE, or doing ALTER TABLE DETACH PARTITION, is far faster than a bulk operation" and avoids "the VACUUM overhead caused by a bulk DELETE". VERIFIED [64].
- TimescaleDB, self-hosted included: columnstore compression is described as typically reducing storage by 90-98% (the vendor's claim); add_retention_policy('conditions', drop_after => INTERVAL '6 months') drops old chunks on a schedule. VERIFIED [65][66].
- Export: DuckDB's postgres extension documents COPY postgres_db.tbl TO 'data.parquet'; its Parquet writer accepts COMPRESSION zstd. VERIFIED [67][68].

| Object storage | Price basis | 1 GB | 10 GB | 50 GB | Tag |
|---|---|---|---|---|---|
| Backblaze B2 | $6.95/TB/mo (was $6 until May 1); "First 10GB storage is always free" | $0 | $0 | about $0.28/mo | Prices VERIFIED [69][70]; totals INFERENCE |
| Cloudflare R2 | $0.015/GB-month; 10 GB-month free; no egress charge | $0 | $0 | $0.60/mo | Prices VERIFIED [71]; totals INFERENCE |
| Hetzner Storage Box BX11 | Flat EUR 3.20/mo for 1 TB | EUR 3.20 | EUR 3.20 | EUR 3.20 | VERIFIED [72] |

| VPS | Plan | Monthly price | Tag |
|---|---|---|---|
| Hetzner | CX23: 2 vCPU, 4 GB, 40 GB | EUR 5.99, labelled "not available" | VERIFIED [73] |
| Hetzner | CPX22: 2 vCPU, 4 GB, 80 GB | from EUR 16.99 (Helsinki); EUR 19.99 (Nuremberg) | VERIFIED [74] |
| Contabo | Cloud VPS 4: 4 vCPU, 8 GB, 100 GB SSD | EUR 4.40 "for the first 24 months"; an unlabelled higher figure read EUR 5.50 in one fetch and EUR 6.66 in another | VERIFIED [75]; conflict shown |
| DigitalOcean | Basic: 2 vCPU, 4 GiB, 80 GiB | $24; 1 vCPU with 2 GiB is $12 | VERIFIED [76] |

## Could not find or open

- The fetch tool failed twice each, retries included, on bybit.com history-data (timeout), jesse.trade/pricing (403) and the Coinalyze docs (truncated). I read all three in a browser instead.
- kaiko.com/pricing returned 404 twice. No Kaiko price is public; a search snippet mentions tiers "From $1,000 per month" (UNVERIFIED).
- alphaarena.ai returned HTTP 429 twice, so Alpha Arena seasons after the first are not covered.
- Not confirmed: Tardis history depth on monthly billing (the page says only "4 years with yearly billing"); row granularity of Binance "metrics" files; whether Bybit order-book downloads need a login (the file list did not); Hummingbot paper-fill logic; maker simulation in Jesse and ta4j.
- Coolify's default disk threshold is not in its docs; I took it from the source code.
- Not checked: Reddit and X reception; the table's on-disk size.

## Sources

1. https://public.bybit.com/ and https://public.bybit.com/trading/BTCUSDT/ , /trading/ETHUSDT/ - directory listings; latest file dated 2026-11-25; sizes from the HTTP headers of BTCUSDT2026-06-15.csv.gz and BTCUSDT2026-11-25.csv.gz.
2. https://www.bybit.com/en/derivative-activity/history-data - page and its list-products and list-files responses (https://www.bybit.com/x-api/quote/public/support/download/list-products); undated.
3. https://t.me/s/Bybit_API_Announcements/348 - Bybit API announcement, 2025-08-21.
4. https://bybit-exchange.github.io/docs/v5/market/kline - undated.
5. https://bybit-exchange.github.io/docs/v5/market/history-fund-rate - undated.
6. https://bybit-exchange.github.io/docs/v5/market/open-interest - undated.
7. https://bybit-exchange.github.io/docs/v5/market/long-short-ratio - undated.
8. https://api.bybit.com/v5/market/kline , /funding/history , /open-interest , /account-ratio - public unauthenticated calls for BTCUSDT (category=linear), 2026-11-27.
9. https://bybit-exchange.github.io/docs/v5/websocket/public/all-liquidation - undated.
10. https://bybit-exchange.github.io/docs/changelog/v5 - entries dated 2025-02-20.
11. https://bybit-exchange.github.io/docs/v5/websocket/public/ticker - undated.
12. https://s3-ap-northeast-1.amazonaws.com/data.binance.vision?delimiter=/&prefix=data/futures/um/daily/ (also .../um/monthly/, .../um/daily/liquidationSnapshot/, .../um/daily/metrics/BTCUSDT/) - bucket listings.
13. https://github.com/binance/binance-public-data - README, undated.
14. https://github.com/binance/binance-public-data/issues/337 - opened 2024-06-14; maintainer reply 2026-10-06.
15. https://developers.binance.com/docs/derivatives/usds-margined-futures/market-data/rest-api/Open-Interest-Statistics - undated.
16. https://docs.tardis.dev/historical-data-details/bybit - undated.
17. https://tardis.dev/ - pricing section, undated.
18. https://docs.tardis.dev/faq/billing-and-subscriptions - undated.
19. https://www.coinglass.com/pricing - monthly-billing view; Black Friday banner "NOV 11 - DEC 1".
20. https://api.coinalyze.net/v1/doc/ - changelog entry 2026-09-06.
21. https://www.kaiko.com/about-kaiko/pricing-and-contracts - undated.
22. https://www.kaiko.com/news/kaiko-acquires-amberdata-in-landmark-digital-asset-data-consolidation - undated; reached by 301 redirect from https://www.amberdata.io/pricing.
23. https://huggingface.co/datasets/ochinimus/crypto-liquidation-ticks - dataset card; data to 2026-08-06.
24. https://api.github.com/repos/freqtrade/freqtrade (same endpoint for hummingbot/hummingbot, nautechsystems/nautilus_trader, jesse-ai/jesse, polakowo/vectorbt, ccxt/ccxt, knowm/XChange, ta4j/ta4j, cassandre-tech/cassandre-trading-bot, neurallayer/roboquant, bybit-exchange/bybit-java-api, TauricResearch/TradingAgents, virattt/ai-hedge-fund, HKUDS/AI-Trader, NoFxAiOS/nofx, ulab-uiuc/live-trade-bench) and https://api.github.com/search/repositories?q=llm+trading+negative+result (also q=FINSABER) - 2026-11-27.
25. https://www.freqtrade.io/en/stable/exchanges/ - undated.
26. https://www.freqtrade.io/en/stable/backtesting/ - undated.
27. https://www.freqtrade.io/en/stable/configuration/ - undated.
28. https://hummingbot.org/exchanges/bybit/ - undated.
29. https://hummingbot.org/client/global-configs/paper-trade/ - undated.
30. https://nautilustrader.io/docs/latest/integrations/bybit - undated.
31. https://nautilustrader.io/docs/latest/concepts/backtesting/trade-execution/ - undated.
32. https://docs.jesse.trade/docs/supported-exchanges/ - undated.
33. https://docs.jesse.trade/docs/livetrade - undated.
34. https://jesse.trade/pricing - list prices; Black Friday 2026 banner.
35. https://github.com/polakowo/vectorbt - README, undated.
36. https://github.com/ccxt/ccxt - README, undated.
37. https://github.com/knowm/XChange - README, undated.
38. https://github.com/neurallayer/roboquant - README, undated.
39. https://arxiv.org/abs/2510.02209 - submitted 2025-10-02, v2 2026-03-02.
40. https://arxiv.org/abs/2505.07078 - submitted 2025-05-11, v6 2026-06-26.
41. https://arxiv.org/abs/2511.03628 - submitted 2025-11-05.
42. https://arxiv.org/abs/2510.11695 - submitted 2025-10-13.
43. https://arxiv.org/abs/2512.10971 - submitted 2025-12-01.
44. https://protos.com/llm-crypto-trading-contest-finds-llms-cant-trade-crypto - 2025-11-04.
45. https://magnusross.github.io/posts/nof1-analysis - 2025-11-14.
46. https://arxiv.org/html/2605.16895v1 - submitted 2026-05-16.
47. https://arxiv.org/abs/2506.07962 - submitted 2025-06-09.
48. https://hn.algolia.com/api/v1/search?query=LLM+trading&tags=story and https://hn.algolia.com/api/v1/items/49605822 (also items 40493026, 49330386, 45625608) - 2026-11-27.
49. https://www.forecastbench.org/ and https://www.forecastbench.org/datasets/ - copyright 2024-2026.
50. https://arxiv.org/abs/2409.19839 - submitted 2024-09-30, v5 2025-02-28.
51. https://arxiv.org/abs/2510.17638 - submitted 2025-10-20.
52. https://huggingface.co/api/datasets?search=alpha+arena (also search=forecastbench) and https://huggingface.co/datasets/layer3xyz/arena-alpha-paired-decisions-v0 - 2026-11-27.
53. https://healthchecks.io/pricing/ - undated.
54. https://healthchecks.io/docs/ and https://healthchecks.io/about/ - undated.
55. https://uptimerobot.com/pricing.md and https://uptimerobot.com/pricing/ - undated; EUR prices vary by region.
56. https://cronitor.io/pricing - undated.
57. https://betterstack.com/pricing - undated.
58. https://coolify.io/docs/core/notifications/overview - undated.
59. https://coolify.io/docs/core/notifications/events - undated.
60. https://raw.githubusercontent.com/coollabsio/coolify/main/database/migrations/2024_10_22_105745_add_server_disk_usage_threshold.php (also 2024_12_17_140637_add_server_disk_usage_check_frequency_to_server_settings_table.php and 2026_09_29_082403_add_disk_usage_notification_interval_to_server_settings_table.php) - main branch, last push 2026-11-26.
61. https://coolify.io/docs/core/infrastructure/servers/automated-docker-cleanup - undated.
62. https://coolify.io/docs/knowledge-base/monitoring - undated.
63. https://healthchecks.io/docs/bash/ - undated.
64. https://www.postgresql.org/docs/current/ddl-partitioning.html - current release docs.
65. https://www.tigerdata.com/docs/use-timescale/latest/compression/compression-policy/ - undated.
66. https://www.tigerdata.com/docs/reference/timescaledb/data-retention/add_retention_policy - undated.
67. https://duckdb.org/docs/2.0/core_extensions/postgres/overview.html - undated.
68. https://duckdb.org/docs/2.0/data/parquet/overview.html - undated.
69. https://www.backblaze.com/cloud-storage/pricing - undated.
70. https://backblaze.com/blog/backblaze-pricing-and-product-updates/ - post date not shown; a search snippet dates it 2026-03-17 (UNVERIFIED).
71. https://developers.cloudflare.com/r2/pricing/ - modified 2026-10-30.
72. https://www.hetzner.com/storage/storage-box/ - undated.
73. https://www.hetzner.com/cloud/cost-optimized/ - undated.
74. https://www.hetzner.com/cloud/regular-performance/ - undated.
75. https://contabo.com/en/vps/ - undated.
76. https://www.digitalocean.com/pricing/droplets - undated.
