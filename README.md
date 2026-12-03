# MarketDump

MarketDump is a Kotlin/JVM bot for crypto paper trading. It trades BTCUSDT and ETHUSDT on the Bybit demo account.

The project was an experiment. Its question was: "Can a committee of AI models find a profitable trade direction?" The answer was no.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/results-dark.svg">
  <img src="docs/assets/results-light.svg" width="960" alt="190 closed trades: 72 closed at take profit, 117 closed at stop loss, and 1 has an unknown exit. The win rate of the AI committee was 37.9%. A random direction with the same exits wins 38.9%.">
</picture>

## Status

The project is closed. The author stopped it on 2026-11-27.

- The bot does not operate.
- The production database and its backups are deleted.
- This repository keeps the code, the experiment records and the results.

For the decision and its reasons, read the `PROJECT CLOSE` entry in [docs/ops/loop/ledger.md](docs/ops/loop/ledger.md).

## How the bot operates

1. The bot collects market data from Bybit and on-chain data from Santiment.
2. At a fixed interval, the bot makes a market context for each symbol. The default interval is 240 minutes.
3. The bot sends the context to three AI providers: Anthropic, OpenAI and Google.
4. Each provider gives a trade direction and a confidence value.
5. The decision engine opens a trade only when the providers agree. The minimum weighted agreement is 2/3. The minimum average confidence is 0.6.
6. The risk manager compares each trade with the loss and size limits.
7. The bot sends the order to the Bybit demo account. Each order has a stop loss and a take profit from the ATR.
8. The bot records the outcome of each trade. A daily job uses the outcomes to change the trust weight of each provider.

The code also has a second direction source, `TREND`. It uses the 4-hour price slope and no AI. It failed its offline gate (Gate B2) on 2026-08-26, so it did not control trades.

### Risk limits

The risk manager applies these limits in code (`strategy/.../RiskManagerImpl.kt`):

| Limit | Default value |
|---|---|
| Maximum daily loss | 3.0% of equity |
| Maximum weekly loss | 7.0% of equity |
| Maximum risk for each trade | 1.0% of equity |
| Maximum position size | 5.0% of equity |
| Maximum total exposure | 30% of equity |
| Maximum leverage | 3.0x |
| Stop loss | Necessary for each trade |

## Results

The AI committee traded on the Bybit demo account from 2026-06-02 to 2026-07-29.

| Item | Value |
|---|---|
| Closed trades | 190 |
| Win rate | 37.9% |
| Mean result for each trade | -0.144% |
| Realized PnL (demo funds) | -$1,369.42 |
| AI cost | $478.30 for 4,173 calls |

A random direction with the same stop loss and take profit wins 38.9% of trades. Thus the committee showed no directional edge. The 95% interval for the true result is -36 to +7 basis points for each trade.

## Safety

> **WARNING:** Keep `MARKETDUMP_BYBIT_MODE=DEMO`. The `PRODUCTION` mode sends orders with real money.

> **WARNING:** Do not commit the `.env.paper` file. This file contains your API keys. Git ignores it by default.

## Requirements

- JDK 21. Gradle uses a JDK 21 toolchain for all modules.
- Docker with Docker Compose. Docker Compose starts PostgreSQL 17 with pgvector.
- API keys for the services that you use. The file `.env.paper.example` shows all variables.

## Build and test

To build all modules and do the unit tests, use this command:

```bash
./gradlew build
```

The PostgreSQL round-trip tests are in a separate task. This task needs Docker:

```bash
./gradlew :storage:postgresTest
```

## Start the bot locally

1. Copy the example file:

   ```bash
   cp .env.paper.example .env.paper
   ```

2. Open `.env.paper`. Replace each `replace-me` value with your key.
3. Make sure that `MARKETDUMP_BYBIT_MODE=DEMO`.
4. Start PostgreSQL and the bot:

   ```bash
   docker compose up -d --build
   ```

5. Get the status of the bot:

   ```bash
   curl http://127.0.0.1:8081/status
   ```

6. To stop the bot, use this command:

   ```bash
   docker compose down
   ```

The bot writes JSON logs to `./logs`. It writes heap dumps and reports to `./reports`.

### Health endpoints

The health server listens on port 8081. Docker Compose opens this port on `127.0.0.1` only.

| Path | Response |
|---|---|
| `/healthz` | The server is alive. |
| `/readyz` | All workers are fresh, and no halt fallback is active. |
| `/workerz` | The heartbeat status of each worker. The Docker health check uses this path. |
| `/metrics` | Runtime metrics. |
| `/status` | The runtime status as JSON: workers, fallbacks, configuration and portfolio. |
| `/threaddump` | A thread dump of the JVM. |

## Offline tools

These Gradle tasks read public Bybit klines only. They do not use API keys or the database. They do not send orders.

| Task | Purpose |
|---|---|
| `:app:exitBacktest` | Compares ATR exits with fixed exits. |
| `:app:exitSweep` | Ranks a grid of ATR exit parameters. |
| `:app:exitRatchetBacktest` | Compares a breakeven ratchet with static ATR exits. |

Example:

```bash
./gradlew :app:exitBacktest --args="BTCUSDT"
```

The task `:app:decisionReplay` replays recorded decisions. It needs a fixture from the production database. That database is deleted, so you cannot export a new fixture.

## Modules

| Module | Contents |
|---|---|
| `core` | Domain models, interfaces and configuration |
| `bybit` | Bybit REST and WebSocket clients, market data and order execution |
| `santiment` | Santiment GraphQL client, metrics and signals |
| `storage` | PostgreSQL repositories (Exposed and HikariCP) |
| `strategy` | Decision engine, risk manager, position sizer, ATR exits and trend rule |
| `ai-common` | Prompt builder, response parser and AI pricing |
| `ai-anthropic`, `ai-openai`, `ai-google` | One client for each AI provider |
| `app` | Entry point, workers, health server and offline tools |

## Documentation

| Path | Contents |
|---|---|
| [AGENTS.md](AGENTS.md) | Rules for coding agents |
| [docs/ops/loop/](docs/ops/loop/) | The experiment loop. `ledger.md` is the primary record of each decision. If a different document does not agree with the ledger, the ledger is correct. |
| [docs/adr/](docs/adr/) | Architecture decision records |
| [docs/specs/](docs/specs/) | Design records for changes that shipped |
| [docs/ultra/](docs/ultra/) | Research notes. Each note shows one point in time. They are not the primary record. |
