package com.marketdump.aianthropic.client

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType

internal const val ANTHROPIC_ENDPOINT = "https://api.anthropic.com/v1/messages"
internal const val ANTHROPIC_VERSION = "2023-06-01"

internal class AnthropicClient(
    private val httpClient: HttpClient,
    private val apiKey: String,
) {
    suspend fun call(request: AnthropicRequest): HttpResponse =
        httpClient.post(ANTHROPIC_ENDPOINT) {
            contentType(ContentType.Application.Json)
            header("x-api-key", apiKey)
            header("anthropic-version", ANTHROPIC_VERSION)
            setBody(request)
        }
}
