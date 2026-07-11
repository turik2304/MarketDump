package com.marketdump.app.backtest.decision

import com.marketdump.app.backtest.ExitRuleBacktestRunner
import com.marketdump.core.config.AppConfig

/**
 * Renders the EFFECTIVE execution-cost provenance into every replay report, so a reader can never
 * mistake which friction a number was computed under (Codex plan review: "distinguish applied from
 * configured"). Three cases:
 *
 *  - NOT_APPLIED: the mode scores RECORDED live outcomes (filter/memory modes) — the replay cost
 *    model never runs, and printing fees as "effective" would be false provenance.
 *  - CONFIG: the mode simulates through [ExitRuleBacktestRunner.netPnlPercent] with the config-driven
 *    legacy/split fees + symmetric slippage (horse-race / restraint / candidate-set / trend-sweep).
 *  - PER_LEG: the maker-fill replay's explicit [ExitRuleBacktestRunner.PerLegFriction] override.
 */
internal object ReplayCostProvenance {

    fun notApplied(): String =
        "**Cost provenance:** replay cost model NOT applied — this mode scores RECORDED live outcomes " +
            "(fees/slippage are whatever production paid at the time)."

    fun fromConfig(config: AppConfig): String {
        val entry = config.exitBacktestEntryFeeBps ?: config.exitBacktestFeeBps
        val tp = config.exitBacktestTpFeeBps ?: config.exitBacktestFeeBps
        val sl = config.exitBacktestSlFeeBps ?: config.exitBacktestFeeBps
        val split = config.exitBacktestEntryFeeBps != null ||
            config.exitBacktestTpFeeBps != null ||
            config.exitBacktestSlFeeBps != null
        val source = if (split) "split-fee config" else "legacy single fee (exitBacktestFeeBps)"
        return "**Cost provenance:** simulated via the ExitKind cost model — entry ${fmt(entry)}bps / " +
            "TP ${fmt(tp)}bps / SL+unresolved+reversal ${fmt(sl)}bps, slippage " +
            "${fmt(config.exitBacktestSlippageBps)}bps both legs (source: $source)."
    }

    fun fromPerLeg(friction: ExitRuleBacktestRunner.PerLegFriction): String =
        "**Cost provenance:** simulated via an explicit per-leg override — entry " +
            "${fmt(friction.entryFeeBps)}bps fee + ${fmt(friction.entrySlippageBps)}bps slippage / " +
            "TP ${fmt(friction.tpFeeBps)}bps + ${fmt(friction.tpSlippageBps)}bps / " +
            "SL+unresolved ${fmt(friction.slFeeBps)}bps + ${fmt(friction.slSlippageBps)}bps."

    private fun fmt(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v)
}
