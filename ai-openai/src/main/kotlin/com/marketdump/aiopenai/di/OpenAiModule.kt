package com.marketdump.aiopenai.di

import com.marketdump.aicommon.AiModel
import com.marketdump.aiopenai.OpenAiAnalysisProvider
import com.marketdump.aiopenai.client.OpenAiClient
import com.marketdump.core.api.AiAnalysisProvider
import com.marketdump.core.config.ApiKeys
import com.marketdump.core.config.AppConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module

val openAiModule = module {
    single(named("openAiHttp")) {
        val cfg: AppConfig = getOrNull() ?: AppConfig.DEFAULT
        // Buffer over the provider-level withTimeout so the coroutine timeout stays the authority.
        val timeoutMs = (cfg.aiCallTimeoutSeconds + 30) * 1000L
        HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            install(HttpTimeout) {
                requestTimeoutMillis = timeoutMs
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = timeoutMs
            }
            expectSuccess = false
        }
    }

    single { OpenAiClient(get(named("openAiHttp")), ApiKeys.OPENAI_API_KEY) }

    single<AiAnalysisProvider>(named("openai")) {
        OpenAiAnalysisProvider(
            name = "openai",
            modelId = AiModel.OPENAI_GPT.id,
            client = get(),
            auditRepo = get(),
            config = get(),
        )
    }
}
