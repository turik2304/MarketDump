package com.marketdump.santiment.client

import com.marketdump.core.logging.TelemetryEmitter
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}
private const val SANTIMENT_URL = "https://api.santiment.net/graphql"
private const val MAX_RETRIES = 3

internal class SantimentGraphQlClient(
    private val httpClient: HttpClient,
    private val circuitBreaker: CircuitBreaker,
    private val apiKey: String,
    private val quotaState: InMemorySantimentQuotaState? = null,
    private val telemetry: TelemetryEmitter? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun query(graphql: String): JsonElement {
        var lastException: Exception? = null
        for (attempt in 1..MAX_RETRIES) {
            try {
                val response = httpClient.post(SANTIMENT_URL) {
                    contentType(ContentType.Application.Json)
                    header("Authorization", "Apikey $apiKey")
                    setBody("""{"query": ${json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(graphql))}}""")
                }
                recordQuotaHeaders(response, was429 = response.status == HttpStatusCode.TooManyRequests)

                if (response.status == HttpStatusCode.TooManyRequests) {
                    throw SantimentRateLimitException(
                        "Santiment returned 429 (quota exhausted); not retrying to avoid burning quota"
                    )
                }

                val body = response.bodyAsText()
                val parsed = json.parseToJsonElement(body)

                val errors = parsed.jsonObject["errors"]
                if (errors != null) {
                    throw SantimentGraphQlException(errors.toString())
                }

                return parsed.jsonObject["data"] ?: throw SantimentApiException("No 'data' field in response")
            } catch (e: SantimentRateLimitException) {
                // Quota errors: do not retry — retries would burn more quota.
                throw e
            } catch (e: SantimentGraphQlException) {
                logger.warn { "Santiment GraphQL error (no retry): ${e.message}" }
                throw e
            } catch (e: Exception) {
                lastException = e
                if (attempt < MAX_RETRIES) {
                    val backoffMs = (1L shl (attempt - 1)) * 1000
                    logger.warn { "Santiment request failed (attempt $attempt/$MAX_RETRIES), retrying in ${backoffMs}ms: ${e.message}" }
                    delay(backoffMs)
                }
            }
        }
        throw lastException ?: SantimentApiException("Exhausted retries")
    }

    private fun recordQuotaHeaders(response: HttpResponse, was429: Boolean) {
        if (quotaState == null) return
        try {
            quotaState.update(
                headers = response.headers,
                now = Clock.System.now(),
                telemetry = telemetry,
                was429 = was429,
            )
        } catch (e: Exception) {
            logger.warn(e) { "Failed to record Santiment quota headers; continuing" }
        }
    }

    suspend fun fetchMetric(metricQuery: MetricQuery): SantimentMetricData {
        val key = metricQuery.metricSlugKey()
        return circuitBreaker.execute(key) {
            val graphql = SantimentQueryBuilder.buildSingleQuery(metricQuery)
            val data = query(graphql)
            parseMetricResponse(data.jsonObject["getMetric"]!!.jsonObject, metricQuery)
        }
    }

    suspend fun fetchMetricsBatch(queries: List<MetricQuery>): Map<String, SantimentMetricData> {
        if (queries.isEmpty()) return emptyMap()

        // Check circuit breakers before making the batch call
        val openKeys = queries.filter { circuitBreaker.isOpen(it.metricSlugKey()) }
        if (openKeys.size == queries.size) {
            throw CircuitOpenException(queries.first().slug, Clock.System.now())
        }
        val activeQueries = queries.filter { !circuitBreaker.isOpen(it.metricSlugKey()) }

        val graphql = SantimentQueryBuilder.buildBatchQuery(activeQueries)
        val data: JsonElement
        try {
            data = query(graphql)
            activeQueries.forEach { circuitBreaker.reset(it.metricSlugKey()) }
        } catch (e: SantimentRateLimitException) {
            // 429 is a global quota signal, not a per-metric failure. Skip the
            // per-metric circuit-breaker fan-out — otherwise one 429 would trip
            // 17–35 metric circuits and block healthy requests for minutes.
            throw e
        } catch (e: Exception) {
            activeQueries.forEach {
                try { circuitBreaker.execute<Unit>(it.metricSlugKey()) { throw e } } catch (_: Exception) {}
            }
            throw e
        }
        val result = mutableMapOf<String, SantimentMetricData>()

        activeQueries.forEachIndexed { index, q ->
            val alias = "${q.metric}_${q.slug}_$index"
                .replace('.', '_')
                .replace('-', '_')
                .replace(' ', '_')
                .let { if (it.first().isDigit()) "m_$it" else it }
            val metricData = data.jsonObject[alias]
            if (metricData != null) {
                try {
                    result[q.metricSlugKey()] = parseMetricResponse(metricData.jsonObject, q)
                } catch (e: Exception) {
                    logger.warn { "Failed to parse metric ${q.metric} for ${q.slug}: ${e.message}" }
                }
            }
        }
        return result
    }

    suspend fun fetchTopHolders(slug: String, from: String, to: String, numberOfHolders: Int = 10): SantimentMetricData {
        val key = "topHoldersPercentOfTotalSupply_${slug}_1d"
        return circuitBreaker.execute(key) {
            val graphql = """
                {
                  topHoldersPercentOfTotalSupply(
                    slug: "$slug"
                    from: "$from"
                    to: "$to"
                    numberOfHolders: $numberOfHolders
                  ) {
                    datetime
                    outsideExchangesPercent
                  }
                }
            """.trimIndent()
            val data = query(graphql)
            val holders = data.jsonObject["topHoldersPercentOfTotalSupply"]?.jsonArray
            val points = holders?.map { point ->
                val obj = point.jsonObject
                SantimentDataPoint(
                    datetime = Instant.parse(obj["datetime"]!!.jsonPrimitive.content),
                    value = obj["outsideExchangesPercent"]!!.jsonPrimitive.double,
                )
            } ?: emptyList()
            SantimentMetricData(
                metric = "topHoldersPercentOfTotalSupply",
                slug = slug,
                interval = "1d",
                dataPoints = points,
            )
        }
    }

    private fun parseMetricResponse(metricObj: JsonObject, query: MetricQuery): SantimentMetricData {
        val timeseries = metricObj["timeseriesData"]?.jsonArray ?: return SantimentMetricData(
            metric = query.metric,
            slug = query.slug,
            interval = query.interval,
            dataPoints = emptyList(),
        )

        val points = timeseries.map { point ->
            val obj = point.jsonObject
            SantimentDataPoint(
                datetime = Instant.parse(obj["datetime"]!!.jsonPrimitive.content),
                value = obj["value"]!!.jsonPrimitive.double,
            )
        }

        return SantimentMetricData(
            metric = query.metric,
            slug = query.slug,
            interval = query.interval,
            dataPoints = points,
        )
    }
}

internal class SantimentGraphQlException(message: String) : RuntimeException(message)
internal class SantimentApiException(message: String) : RuntimeException(message)
internal class SantimentRateLimitException(message: String) : RuntimeException(message)
