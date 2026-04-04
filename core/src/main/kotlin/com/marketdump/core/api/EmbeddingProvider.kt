package com.marketdump.core.api

/**
 * Provider-agnostic embedding generation for hybrid knowledge retrieval (ADR-001 §11.3).
 */
interface EmbeddingProvider {
    val modelId: String
    val dimensions: Int

    suspend fun generateEmbedding(text: String): FloatArray

    suspend fun generateEmbeddings(texts: List<String>): List<FloatArray> =
        texts.map { generateEmbedding(it) }
}
