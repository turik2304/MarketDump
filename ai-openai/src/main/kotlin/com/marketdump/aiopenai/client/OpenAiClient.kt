package com.marketdump.aiopenai.client

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType

internal const val OPENAI_ENDPOINT = "https://api.openai.com/v1/responses"

/**
 * Thin Ktor wrapper around OpenAI /v1/responses.
 *
 * Only handles HTTP transport — retry, parsing, and audit live in the provider.
 */
internal class OpenAiClient(
    private val httpClient: HttpClient,
    private val apiKey: String,
) {
    suspend fun call(request: OpenAiRequest): HttpResponse =
        httpClient.post(OPENAI_ENDPOINT) {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer $apiKey")
            setBody(request)
        }

    suspend fun HttpResponse.bodyText(): String = this.bodyAsText()
}
