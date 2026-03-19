package com.marketdump.core.api

/**
 * Provider for generating embeddings used by RAG workflows.
 */
interface EmbeddingProvider {
    suspend fun generateEmbedding(text: String): FloatArray
}
