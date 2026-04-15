package com.marketdump.aigoogle.client

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType

internal const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

internal class GeminiClient(
    private val httpClient: HttpClient,
    private val apiKey: String,
) {
    suspend fun call(modelId: String, request: GeminiRequest): HttpResponse =
        httpClient.post("$GEMINI_BASE/$modelId:generateContent?key=$apiKey") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }
}
