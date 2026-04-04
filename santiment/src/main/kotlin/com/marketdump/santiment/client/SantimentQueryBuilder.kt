package com.marketdump.santiment.client

internal object SantimentQueryBuilder {

    fun buildSingleQuery(query: MetricQuery): String {
        return """
            {
              getMetric(metric: "${query.metric}") {
                timeseriesData(
                  slug: "${query.slug}"
                  from: "${query.from}"
                  to: "${query.to}"
                  interval: "${query.interval}"
                ) {
                  datetime
                  value
                }
              }
            }
        """.trimIndent()
    }

    fun buildBatchQuery(queries: List<MetricQuery>): String {
        val fields = queries.mapIndexed { index, query ->
            val alias = sanitizeAlias("${query.metric}_${query.slug}_$index")
            """
              $alias: getMetric(metric: "${query.metric}") {
                timeseriesData(
                  slug: "${query.slug}"
                  from: "${query.from}"
                  to: "${query.to}"
                  interval: "${query.interval}"
                ) {
                  datetime
                  value
                }
              }
            """.trimIndent()
        }
        return "{\n${fields.joinToString("\n")}\n}"
    }

    private fun sanitizeAlias(raw: String): String =
        raw.replace('.', '_')
            .replace('-', '_')
            .replace(' ', '_')
            .let { if (it.first().isDigit()) "m_$it" else it }
}
