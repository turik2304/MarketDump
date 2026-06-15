package com.marketdump.app.backtest.decision

import com.marketdump.core.model.SignalDirection
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for the trend-alignment entry filter (Loop 34). Pure: builds a feature set with a 4h slope + a
 * taken direction directly (no klines, no runner). The veto rule is: LONG iff slope < -margin, SHORT iff
 * slope > +margin; with-trend, near-flat (deadband), the exact +/-margin boundary, null slope, and null/NEUTRAL
 * direction all KEEP. Sign convention matches the horse-race B1 arm ([HorseRaceArms.trendDirection]).
 */
class TrendAlignFilterTest {

    private val noVotes = ProviderVotes(emptyList())

    private fun feat(slope: Double?, dir: SignalDirection?) =
        ReplayFeatureSet(mapOf(FeatureKey.TREND_SLOPE_PCT_4H to slope), takenDirection = dir)

    @Test
    fun `vetoes counter-trend LONG (slope down) and SHORT (slope up) at margin 0`() {
        val f = TrendAlignFilter(0.0)
        assertTrue(f.decide(feat(-0.2, SignalDirection.LONG), noVotes) is ReplayAction.Veto) // LONG into a downtrend
        assertTrue(f.decide(feat(0.2, SignalDirection.SHORT), noVotes) is ReplayAction.Veto) // SHORT into an uptrend
    }

    @Test
    fun `keeps with-trend trades on both sides`() {
        val f = TrendAlignFilter(0.0)
        assertTrue(f.decide(feat(0.2, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(feat(-0.2, SignalDirection.SHORT), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `keeps trades inside the deadband and vetoes beyond it`() {
        val f = TrendAlignFilter(0.05)
        // counter-trend but within the deadband (|slope| <= margin) ⇒ keep
        assertTrue(f.decide(feat(-0.03, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(feat(0.03, SignalDirection.SHORT), noVotes) is ReplayAction.TakeRecorded)
        // counter-trend beyond the deadband ⇒ veto
        assertTrue(f.decide(feat(-0.10, SignalDirection.LONG), noVotes) is ReplayAction.Veto)
        assertTrue(f.decide(feat(0.10, SignalDirection.SHORT), noVotes) is ReplayAction.Veto)
    }

    @Test
    fun `exact-flat slope is kept at margin 0`() {
        val f = TrendAlignFilter(0.0)
        assertTrue(f.decide(feat(0.0, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded)
        assertTrue(f.decide(feat(0.0, SignalDirection.SHORT), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `exact plus or minus margin boundary is kept (strict inequality)`() {
        val f = TrendAlignFilter(0.05)
        // LONG with slope == -margin: -0.05 < -0.05 is false ⇒ keep
        assertTrue(f.decide(feat(-0.05, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded)
        // SHORT with slope == +margin: 0.05 > 0.05 is false ⇒ keep
        assertTrue(f.decide(feat(0.05, SignalDirection.SHORT), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `fails open on a null slope and on a null or NEUTRAL direction`() {
        val f = TrendAlignFilter(0.0)
        assertTrue(f.decide(feat(null, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded) // null slope
        assertTrue(f.decide(feat(-0.5, null), noVotes) is ReplayAction.TakeRecorded) // null direction
        assertTrue(f.decide(feat(-0.5, SignalDirection.NEUTRAL), noVotes) is ReplayAction.TakeRecorded) // NEUTRAL
    }

    @Test
    fun `a larger margin vetoes a subset of a smaller margin (monotonic)`() {
        // a mild counter-trend LONG (slope -0.04): vetoed at margin 0, kept once the deadband widens to 0.05
        assertTrue(TrendAlignFilter(0.0).decide(feat(-0.04, SignalDirection.LONG), noVotes) is ReplayAction.Veto)
        assertTrue(TrendAlignFilter(0.05).decide(feat(-0.04, SignalDirection.LONG), noVotes) is ReplayAction.TakeRecorded)
    }

    @Test
    fun `veto reason embeds the direction, slope, and margin (operators inspect the audit)`() {
        val v = TrendAlignFilter(0.0).decide(feat(-0.2, SignalDirection.LONG), noVotes)
        assertTrue(v is ReplayAction.Veto)
        val reason = (v as ReplayAction.Veto).reason
        assertTrue(reason.contains("LONG"), "reason should name the direction: $reason")
        assertTrue(reason.contains("-0.2"), "reason should include the slope: $reason")
        assertTrue(reason.contains("margin=0.0"), "reason should include the margin: $reason")
    }

    @Test
    fun `name flags primary vs sensitivity`() {
        assertTrue(TrendAlignFilter(0.0).name.contains("[PRIMARY]"))
        assertTrue(TrendAlignFilter(0.05).name.contains("SENSITIVITY"))
    }
}
