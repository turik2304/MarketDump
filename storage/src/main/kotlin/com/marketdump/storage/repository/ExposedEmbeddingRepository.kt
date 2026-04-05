package com.marketdump.storage.repository

import com.marketdump.core.api.EmbeddingRecord
import com.marketdump.core.api.EmbeddingRepository
import com.marketdump.storage.dbQuery
import com.marketdump.storage.table.EmbeddingsTable
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import org.jetbrains.exposed.v1.core.*

private val logger = KotlinLogging.logger {}
private val json = Json { ignoreUnknownKeys = true }

/**
 * Minimal EmbeddingRepository backed by Exposed. Vector similarity search
 * is not implemented here — it requires pgvector raw SQL which will be
 * added in Phase 3 when embeddings are actually used.
 *
 * For now: stores/retrieves embeddings by key, supports namespace filtering.
 */
internal class ExposedEmbeddingRepository : EmbeddingRepository {

    override suspend fun upsert(record: EmbeddingRecord) = dbQuery {
        EmbeddingsTable.upsert {
            it[key] = record.key
            it[namespace] = record.namespace
            it[text] = record.text
            it[metadata] = json.encodeToString(kotlinx.serialization.serializer<Map<String, String>>(), record.metadata)
            it[createdAt] = record.createdAt
            it[qualityScore] = record.qualityScore
            it[decayFactor] = record.decayFactor
            it[lastAccessedAt] = record.lastAccessedAt
        }
        Unit
    }

    override suspend fun findSimilar(
        vector: FloatArray,
        namespace: String?,
        metadata: Map<String, String>,
        limit: Int,
    ): List<EmbeddingRecord> {
        // Phase 3: implement pgvector cosine similarity search via raw SQL
        // For now, return empty — no vector column exists yet
        logger.warn { "findSimilar called but pgvector search not yet implemented" }
        return emptyList()
    }

    override suspend fun prune(minQualityScore: Double, maxAge: Duration): Int = dbQuery {
        val cutoff = Clock.System.now() - maxAge
        EmbeddingsTable.deleteWhere {
            (qualityScore less minQualityScore) and (createdAt less cutoff)
        }
    }
}
