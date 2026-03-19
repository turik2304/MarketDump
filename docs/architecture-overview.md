# MarketDump Architecture Overview

This document is a quick visual reference for the current target architecture of MarketDump.

For the full rationale and design decisions, see:
- `docs/adr/001-system-architecture.md`
- `docs/adr/002-santiment-integration.md`
- `docs/adr/003-bybit-integration.md`
- `docs/adr/004-telegram-integration.md`
- test msg

## High-Level System View

```mermaid
flowchart LR
    subgraph externalSources [External Sources]
        bybit[Bybit]
        santiment[Santiment]
        telegram[Telegram]
    end

    subgraph collectors [Collectors]
        bybitCollector[BybitCollector]
        santimentCollector[SantimentCollector]
        telegramCollector[TelegramCollector]
    end

    subgraph coreContracts [Core Contracts]
        marketEvent[MarketEvent]
        dataCollector[DataCollector]
        eventBus[EventBus]
        repositories[RepositoryInterfaces]
        decisionEngine[DecisionEngine]
        riskManager[RiskManager]
        tradeExecutor[TradeExecutor]
        aiProvider[AiAnalysisProvider]
    end

    subgraph runtime [Runtime Modules]
        pipeline[AnalysisPipeline]
        aiEngine[AiEngine]
        strategy[StrategyEngine]
        storage[Storage]
    end

    bybit --> bybitCollector
    santiment --> santimentCollector
    telegram --> telegramCollector

    bybitCollector --> marketEvent
    santimentCollector --> marketEvent
    telegramCollector --> marketEvent

    marketEvent --> eventBus
    eventBus --> pipeline
    eventBus --> storage

    pipeline --> aiEngine
    aiEngine --> strategy
    strategy --> riskManager
    riskManager --> decisionEngine
    decisionEngine --> tradeExecutor

    storage --> repositories
    aiEngine --> aiProvider
```

## Trading Strategy Flow

```mermaid
flowchart TD
    incoming[Incoming Market Events] --> normalize[Normalize To MarketEvent]
    normalize --> store[Store Raw Events]
    normalize --> batch[Batch Relevant Context]

    batch --> analyze[AI Analysis]
    analyze --> signals[Structured Signals]
    signals --> consensus[Consensus Check]

    consensus -->|Weak| skip[Log And Skip]
    consensus -->|Strong Enough| risk[Risk Assessment]

    risk -->|Rejected| block[Log And Skip]
    risk -->|Approved| size[Position Sizing]

    size --> decide[Create TradingDecision]
    decide --> execute[Paper Or Live Execution]
    execute --> outcome[Track Outcome]
    outcome --> learn[RAG And Performance Feedback]
    learn --> analyze
```

## Layer Responsibilities

- **`core`**: shared language of the system: models, contracts, config, and module boundaries
- **collectors**: pull data from external systems and normalize it into `MarketEvent`
- **pipeline**: distribute events and orchestrate event-to-analysis flow
- **ai + strategy**: interpret signals, enforce risk rules, and produce decisions
- **storage**: persist events, decisions, outcomes, and embeddings

## Recommended Implementation Order

```mermaid
flowchart LR
    core[1 Core] --> pipeline[2 Pipeline]
    pipeline --> storage[3 Storage]
    storage --> bybit[4 Bybit Collector]
    bybit --> ai[5 AI Engine]
    ai --> strategy[6 Strategy And Risk]
    strategy --> santiment[7 Santiment]
    santiment --> telegram[8 Telegram]
    telegram --> learning[9 Learning And RAG]
```

## Practical Reading

- Start with `core` to define stable contracts
- Add `pipeline` to make the system flow
- Add `storage` to give the system memory
- Add collectors to supply real events
- Add AI and strategy to turn events into decisions
- Add learning and RAG to close the feedback loop
