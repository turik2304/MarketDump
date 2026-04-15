package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.json.jsonb

internal object AiCallAuditsTable : Table("ai_call_audits") {
    val id = varchar("id", 64)
    val cycleId = varchar("cycle_id", 64)
    val provider = varchar("provider", 32)
    val modelId = varchar("model_id", 64)
    val symbol = varchar("symbol", 16)
    val promptHash = varchar("prompt_hash", 64)
    val promptExcerpt = text("prompt_excerpt")
    val responseExcerpt = text("response_excerpt")
    val payload = jsonb("payload", { it }, { it })
    val inputTokens = integer("input_tokens")
    val outputTokens = integer("output_tokens")
    val thinkingTokens = integer("thinking_tokens").nullable()
    val costUsd = double("cost_usd")
    val latencyMs = long("latency_ms")
    val status = varchar("status", 32)
    val errorMessage = text("error_message").nullable()
    val timestamp = timestamp("timestamp")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, timestamp)
        index(false, provider, timestamp)
        index(false, cycleId)
        index(false, costUsd)
    }
}
