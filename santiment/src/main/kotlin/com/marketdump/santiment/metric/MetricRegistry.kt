package com.marketdump.santiment.metric

internal enum class AssetTier { TIER_1, TIER_2 }

internal data class TrackedAsset(
    val slug: String,
    val ticker: String,
    val tier: AssetTier,
)

internal enum class MetricCategory {
    ON_CHAIN_ACTIVITY,
    EXCHANGE_FLOW,
    WHALE_ACTIVITY,
    VALUATION,
    SUPPLY_PROFITABILITY,
    TOKEN_AGE,
    SOCIAL,
    DEVELOPMENT,
    DERIVATIVES,
    HOLDER_DISTRIBUTION,
}

internal enum class PollingFrequency(val intervalMs: Long) {
    HOURLY(3_600_000L),
    FOUR_HOURLY(14_400_000L),
    DAILY(86_400_000L),
}

internal data class MetricDefinition(
    val name: String,
    val category: MetricCategory,
    val interval: String,
    val frequency: PollingFrequency,
    val isSocial: Boolean = false,
    val isTailRisk: Boolean = false,
    val tier2Excluded: Boolean = false,
)

internal object MetricRegistry {

    val assets: List<TrackedAsset> = listOf(
        TrackedAsset("bitcoin", "BTC", AssetTier.TIER_1),
        TrackedAsset("ethereum", "ETH", AssetTier.TIER_1),
        TrackedAsset("solana", "SOL", AssetTier.TIER_2),
        TrackedAsset("binancecoin", "BNB", AssetTier.TIER_2),
        TrackedAsset("ripple", "XRP", AssetTier.TIER_2),
        TrackedAsset("cardano", "ADA", AssetTier.TIER_2),
        TrackedAsset("avalanche", "AVAX", AssetTier.TIER_2),
        TrackedAsset("chainlink", "LINK", AssetTier.TIER_2),
    )

    val metrics: List<MetricDefinition> = buildList {
        // On-Chain Activity (daily)
        add(MetricDefinition("daily_active_addresses", MetricCategory.ON_CHAIN_ACTIVITY, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("transaction_volume", MetricCategory.ON_CHAIN_ACTIVITY, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("velocity", MetricCategory.ON_CHAIN_ACTIVITY, "1d", PollingFrequency.FOUR_HOURLY))

        // Exchange Flow (hourly + daily)
        add(MetricDefinition("exchange_inflow", MetricCategory.EXCHANGE_FLOW, "1h", PollingFrequency.HOURLY))
        add(MetricDefinition("exchange_inflow", MetricCategory.EXCHANGE_FLOW, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("exchange_outflow", MetricCategory.EXCHANGE_FLOW, "1h", PollingFrequency.HOURLY))
        add(MetricDefinition("exchange_outflow", MetricCategory.EXCHANGE_FLOW, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("exchange_balance", MetricCategory.EXCHANGE_FLOW, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("exchange_inflow_per_exchange", MetricCategory.EXCHANGE_FLOW, "1d", PollingFrequency.DAILY))
        add(MetricDefinition("exchange_outflow_per_exchange", MetricCategory.EXCHANGE_FLOW, "1d", PollingFrequency.DAILY))

        // Whale Activity (hourly + daily)
        add(MetricDefinition("whale_transaction_count_100k_usd_to_inf", MetricCategory.WHALE_ACTIVITY, "1h", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("whale_transaction_count_100k_usd_to_inf", MetricCategory.WHALE_ACTIVITY, "1d", PollingFrequency.FOUR_HOURLY))
        // topHoldersPercentOfTotalSupply uses a separate query (not getMetric), handled by custom fetch path
        // Not included in standard batch polling — requires dedicated implementation

        // Valuation
        add(MetricDefinition("mvrv_usd", MetricCategory.VALUATION, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("mvrv_usd_intraday", MetricCategory.VALUATION, "1h", PollingFrequency.HOURLY))
        add(MetricDefinition("nvt_ratio", MetricCategory.VALUATION, "1d", PollingFrequency.FOUR_HOURLY))

        // Supply & Profitability
        add(MetricDefinition("percent_of_total_supply_on_exchanges", MetricCategory.SUPPLY_PROFITABILITY, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("supply_in_profit", MetricCategory.SUPPLY_PROFITABILITY, "1d", PollingFrequency.FOUR_HOURLY))
        add(MetricDefinition("network_realized_profit_loss", MetricCategory.SUPPLY_PROFITABILITY, "1d", PollingFrequency.FOUR_HOURLY, isTailRisk = true))

        // Token Age & Dormancy (daily, tail-risk)
        add(MetricDefinition("age_consumed", MetricCategory.TOKEN_AGE, "1d", PollingFrequency.DAILY, isTailRisk = true))
        add(MetricDefinition("dormant_circulation_365d", MetricCategory.TOKEN_AGE, "1d", PollingFrequency.DAILY, isTailRisk = true))
        add(MetricDefinition("mean_coin_age", MetricCategory.TOKEN_AGE, "1d", PollingFrequency.DAILY))

        // Social (hourly + daily)
        add(MetricDefinition("social_volume_total", MetricCategory.SOCIAL, "1h", PollingFrequency.HOURLY, isSocial = true))
        add(MetricDefinition("social_volume_total", MetricCategory.SOCIAL, "1d", PollingFrequency.FOUR_HOURLY, isSocial = true))
        add(MetricDefinition("social_dominance_total", MetricCategory.SOCIAL, "1d", PollingFrequency.FOUR_HOURLY, isSocial = true))
        add(MetricDefinition("sentiment_volume_consumed_total", MetricCategory.SOCIAL, "1h", PollingFrequency.HOURLY, isSocial = true))
        add(MetricDefinition("sentiment_volume_consumed_total", MetricCategory.SOCIAL, "1d", PollingFrequency.FOUR_HOURLY, isSocial = true))
        add(MetricDefinition("weighted_sentiment_total", MetricCategory.SOCIAL, "1h", PollingFrequency.HOURLY, isSocial = true))
        add(MetricDefinition("weighted_sentiment_total", MetricCategory.SOCIAL, "1d", PollingFrequency.FOUR_HOURLY, isSocial = true))

        // Development (daily + weekly)
        add(MetricDefinition("dev_activity", MetricCategory.DEVELOPMENT, "1d", PollingFrequency.DAILY))
        add(MetricDefinition("dev_activity_contributors_count", MetricCategory.DEVELOPMENT, "1d", PollingFrequency.DAILY))
        add(MetricDefinition("dev_activity_contributors_count", MetricCategory.DEVELOPMENT, "1w", PollingFrequency.DAILY))

        // Derivatives (multiple intervals)
        add(MetricDefinition("funding_rate_busd", MetricCategory.DERIVATIVES, "8h", PollingFrequency.HOURLY))
        add(MetricDefinition("open_interest", MetricCategory.DERIVATIVES, "5m", PollingFrequency.HOURLY))
        add(MetricDefinition("open_interest", MetricCategory.DERIVATIVES, "1h", PollingFrequency.HOURLY))

        // Holder Distribution (daily, Tier 1 only)
        add(MetricDefinition("holders_distribution_0.001_to_0.01", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_0.01_to_0.1", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_0.1_to_1", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_1_to_10", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_10_to_100", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_100_to_1000", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_1000_to_10000", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
        add(MetricDefinition("holders_distribution_10000_to_100000", MetricCategory.HOLDER_DISTRIBUTION, "1d", PollingFrequency.DAILY, tier2Excluded = true))
    }

    fun metricsForAsset(asset: TrackedAsset): List<MetricDefinition> =
        metrics.filter { !(it.tier2Excluded && asset.tier == AssetTier.TIER_2) }

    fun metricsByFrequency(freq: PollingFrequency): List<MetricDefinition> =
        metrics.filter { it.frequency == freq }

    val signalRuleDependencies: Map<String, Set<String>> = mapOf(
        "WHALE_ACCUMULATION" to setOf("exchange_outflow", "whale_transaction_count_100k_usd_to_inf", "exchange_balance"),
        "DISTRIBUTION_EXIT" to setOf("exchange_inflow", "age_consumed", "mvrv_usd"),
        "FOMO_TOP" to setOf("social_volume_total", "weighted_sentiment_total", "funding_rate_busd", "mvrv_usd"),
        "CAPITULATION_BOTTOM" to setOf("network_realized_profit_loss", "supply_in_profit", "weighted_sentiment_total", "exchange_outflow"),
        "DERIVATIVE_SQUEEZE" to setOf("funding_rate_busd", "open_interest", "exchange_balance"),
        "HEALTHY_TREND" to setOf("daily_active_addresses", "dev_activity", "mvrv_usd", "exchange_balance"),
    )
}
