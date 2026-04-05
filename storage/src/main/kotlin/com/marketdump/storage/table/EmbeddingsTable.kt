package com.marketdump.storage.table

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.json.jsonb
import org.jetbrains.exposed.v1.datetime.timestamp

/**
 * pgvector column is managed via raw SQL (CREATE EXTENSION vector + ALTER TABLE).
 * Exposed doesn't natively support vector types. The 'embedding' column is
 * created by DatabaseFactory after SchemaUtils.create().
 */
internal object EmbeddingsTable : Table("embeddings") {
    val key = varchar("key", 256)
    val namespace = varchar("namespace", 32)
    val text = text("text")
    val vectorData = text("vector_data").default("[]") // float array serialized as JSON; pgvector column added in Phase 3
    val metadata = jsonb("metadata", { it }, { it }).default("{}")
    val createdAt = timestamp("created_at")
    val qualityScore = double("quality_score").default(0.0)
    val decayFactor = double("decay_factor").default(1.0)
    val lastAccessedAt = timestamp("last_accessed_at").nullable()

    override val primaryKey = PrimaryKey(key)

    init {
        index(false, namespace)
    }
}
