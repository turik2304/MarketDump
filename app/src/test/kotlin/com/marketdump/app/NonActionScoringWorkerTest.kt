package com.marketdump.app

import com.marketdump.core.api.KlineProvider
import com.marketdump.core.api.NonActionRepository
import com.marketdump.core.config.AppConfig
import com.marketdump.core.model.DataSource
import com.marketdump.core.model.MarketEvent
import com.marketdump.core.model.NonActionRecord
import com.marketdump.core.model.SignalDirection
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * B.P0′ NonAction counterfactual scorer tests. Fixed-plan geometry (exitAtrEnabled=false) gives deterministic
 * TP/SL prices (defaults: SL = entry × (maxRisk/maxPos = 0.2), TP = ±3%), so sign / tie-break / lookahead-filter
 * behavior is asserted without depending on ATR math. The ATR lookahead filter uses a differential test.
 *
 * Storage layer note: there is no storage test harness in this repo; `findUnscored` SQL semantics are modeled
 * faithfully by [FakeNonActionRepo] (reviewed_at IS NULL + [notOlderThan, maturedBefore) + ASC + limit) and
 * verified end-to-end on deploy (backlog drains, sign spot-checked).
 */
class NonActionScoringWorkerTest {

    private val symbol = "BTCUSDT"
    private val nowMs = 1_700_000_000_000L
    private val hour = 3_600_000L
    private val min5 = 300_000L
    private val now = Instant.fromEpochMilliseconds(nowMs)
    private val t = nowMs - 7 * hour // matured: 7h ago vs the 6h horizon

    private fun cfg(
        enabled: Boolean = true,
        exitAtr: Boolean = false,
        fallback: Boolean = false,
        horizonHours: Double = 6.0,
        pathInterval: String = "5",
        maxAgeHours: Double = 168.0,
        batch: Int = 25,
    ) = AppConfig.DEFAULT.copy(
        nonActionScoringEnabled = enabled,
        exitAtrEnabled = exitAtr,
        exitAtrFallbackToFixed = fallback,
        nonActionScoringHorizonHours = horizonHours,
        nonActionScoringPathInterval = pathInterval,
        nonActionScoringMaxAgeHours = maxAgeHours,
        nonActionScoringBatchSize = batch,
    )

    private fun candle(startMs: Long, high: Double, low: Double, close: Double, interval: String, confirmed: Boolean = true) =
        MarketEvent.CandleUpdate(
            id = "c_${interval}_$startMs",
            timestamp = Instant.fromEpochMilliseconds(startMs),
            source = DataSource.BYBIT,
            symbol = symbol,
            interval = interval,
            open = close,
            high = high,
            low = low,
            close = close,
            volume = 1.0,
            confirmed = confirmed,
        )

    private fun na(id: String, tMs: Long = t, direction: SignalDirection = SignalDirection.SHORT, entry: Double = 100.0) =
        NonActionRecord(id, Instant.fromEpochMilliseconds(tMs), symbol, direction, "low_confidence", 0.5, entry)

    /** [n] flat 1h candles, all fully closed by [t] (start = t − k·1h, k=1..n). Range 99..101 ⇒ ATR ≈ 2% of 100. */
    private fun atrCandles(n: Int) = (1..n).map { candle(startMs = t - it * hour, high = 101.0, low = 99.0, close = 100.0, interval = "60") }

    private fun worker(repo: NonActionRepository, provider: KlineProvider, config: AppConfig = cfg()) =
        NonActionScoringWorker(config, repo, provider)

    // ---- sign / tie-break ----

    @Test
    fun `SHORT path hitting TP scores positive`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1"))) // SHORT entry 100 ⇒ fixed TP=97, SL=120
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertNotNull(repo.updated["r1"], "row should be scored")
        assertTrue(repo.updated["r1"]!! > 0.0, "SHORT reaching TP should be positive, was ${repo.updated["r1"]}")
    }

    @Test
    fun `SHORT path hitting SL scores negative`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 121.0, low = 100.0, close = 115.0, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertTrue(repo.updated["r1"]!! < 0.0, "SHORT reaching SL should be negative, was ${repo.updated["r1"]}")
    }

    @Test
    fun `both-touched candle resolves pessimistically to the stop`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        // One candle spans BOTH the SHORT TP (97) and SL (120): ambiguous → assume the stop (loss).
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 121.0, low = 96.0, close = 110.0, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertNotNull(repo.updated["r1"], "ambiguous candle must still be scored, not skipped")
        assertTrue(repo.updated["r1"]!! < 0.0, "Both→SL is pessimistic (loss), was ${repo.updated["r1"]}")
    }

    @Test
    fun `unresolved path marks to window-end and still scores`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        // Flat candles never touch TP(97) or SL(120); last close 101 ⇒ SHORT marked to 101 (a loss).
        val provider = FakeKlineProvider(mapOf("5" to listOf(
            candle(t + min5, high = 101.0, low = 99.0, close = 100.0, interval = "5"),
            candle(t + 2 * min5, high = 101.5, low = 99.5, close = 101.0, interval = "5"),
        )))
        worker(repo, provider).runCycle(now)
        assertNotNull(repo.updated["r1"], "unresolved path must be scored (window-end mark), not skipped")
    }

    @Test
    fun `LONG path hitting TP scores positive`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1", direction = SignalDirection.LONG))) // LONG ⇒ TP=103, SL=80
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 104.0, low = 99.0, close = 103.5, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertTrue(repo.updated["r1"]!! > 0.0, "LONG reaching TP should be positive, was ${repo.updated["r1"]}")
    }

    // ---- maturity / backlog bounds (findUnscored contract) ----

    @Test
    fun `immature row inside the horizon is not scored`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1", tMs = nowMs - 1 * hour))) // 1h old < 6h horizon ⇒ not matured
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(nowMs - 1 * hour + min5, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertFalse(repo.updated.containsKey("r1"), "immature row must not be scored")
        assertFalse(repo.reviewed.contains("r1"), "immature row must not be touched")
    }

    @Test
    fun `row older than maxAge is out of backlog reach`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1", tMs = nowMs - 200 * hour))) // 200h old vs 168h maxAge
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(nowMs - 200 * hour + min5, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        worker(repo, provider).runCycle(now)
        assertFalse(repo.updated.containsKey("r1"))
        assertFalse(repo.reviewed.contains("r1"))
    }

    // ---- skip classification ----

    @Test
    fun `non-positive entry is terminal-skipped`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1", entry = 0.0)))
        worker(repo, FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, 101.0, 96.0, 100.0, "5"))))).runCycle(now)
        assertTrue(repo.reviewed.contains("r1"), "zero entry → terminal markReviewed")
        assertFalse(repo.updated.containsKey("r1"))
    }

    @Test
    fun `neutral direction is terminal-skipped`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1", direction = SignalDirection.NEUTRAL)))
        worker(repo, FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, 101.0, 96.0, 100.0, "5"))))).runCycle(now)
        assertTrue(repo.reviewed.contains("r1"))
        assertFalse(repo.updated.containsKey("r1"))
    }

    @Test
    fun `matured row with no forward klines is terminal-skipped`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        worker(repo, FakeKlineProvider(emptyMap())).runCycle(now) // no path candles at all
        assertTrue(repo.reviewed.contains("r1"), "no forward data on a matured row → terminal (won't ever score)")
        assertFalse(repo.updated.containsKey("r1"))
    }

    @Test
    fun `kline provider error leaves the row for retry (transient)`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, 101.0, 96.0, 100.0, "5"))), throwForSymbol = symbol)
        worker(repo, provider).runCycle(now)
        assertFalse(repo.updated.containsKey("r1"), "provider error must not score")
        assertFalse(repo.reviewed.contains("r1"), "provider error is transient — do NOT markReviewed")
        assertNull(repo.rows["r1"]!!.reviewedAt, "row stays unreviewed so it is retried next cycle")
    }

    @Test
    fun `scored row is not re-scored on the next cycle`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        val w = worker(repo, provider)
        w.runCycle(now)
        w.runCycle(now)
        assertEquals(1, repo.updateCount["r1"], "reviewed_at must exclude an already-scored row from findUnscored")
    }

    @Test
    fun `batch size caps rows scored per cycle, oldest first`() = runTest {
        val repo = FakeNonActionRepo(listOf(
            na("old", tMs = t - 2 * hour),
            na("mid", tMs = t - 1 * hour),
            na("new", tMs = t),
        ))
        // TP candle at start=t lands inside BOTH the old (t−2h) and mid (t−1h) forward windows.
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        worker(repo, provider, cfg(batch = 2)).runCycle(now)
        assertTrue(repo.updated.containsKey("old") && repo.updated.containsKey("mid"), "two oldest scored")
        assertFalse(repo.updated.containsKey("new"), "newest deferred by batch cap")
    }

    // ---- production exit-policy mirror ----

    @Test
    fun `ATR unavailable with fallback disabled is terminal-skipped`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        // exitAtr on, NO 60m candles ⇒ atrPlanFor null; fallback off ⇒ production would NoAction ⇒ terminal.
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, 101.0, 96.0, 100.0, "5"))))
        worker(repo, provider, cfg(exitAtr = true, fallback = false)).runCycle(now)
        assertTrue(repo.reviewed.contains("r1"), "primary-interval ATR unavailable + no fallback → terminal")
        assertFalse(repo.updated.containsKey("r1"))
    }

    @Test
    fun `ATR unavailable is terminal-skipped even when fallback-to-fixed is enabled`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        // exitAtr on, NO 60m candles ⇒ atrPlanFor null. We do NOT reproduce production's multi-interval ATR
        // fallback, so we never substitute fixed (it could fabricate a plan production wouldn't use) — terminal.
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t + min5, high = 101.0, low = 96.0, close = 100.0, interval = "5"))))
        worker(repo, provider, cfg(exitAtr = true, fallback = true)).runCycle(now)
        assertTrue(repo.reviewed.contains("r1"), "primary-ATR miss → terminal even with fallback=true")
        assertFalse(repo.updated.containsKey("r1"))
    }

    // ---- lookahead-free filters ----

    @Test
    fun `pre-entry ATR ignores candles not closed by the decision instant`() = runTest {
        // Differential: a wild candle starting AT t (closes after t) must not change the ATR-based score.
        val pathHitTp = listOf(candle(t + min5, high = 101.0, low = 50.0, close = 100.0, interval = "5")) // low ≪ any target ⇒ TP at plan.target
        val clean = atrCandles(16)
        val wildAfterT = candle(startMs = t, high = 500.0, low = 1.0, close = 100.0, interval = "60") // start=t ⇒ start+1h>t ⇒ must be filtered

        val repoA = FakeNonActionRepo(listOf(na("r1")))
        worker(repoA, FakeKlineProvider(mapOf("60" to clean, "5" to pathHitTp)), cfg(exitAtr = true)).runCycle(now)
        val repoB = FakeNonActionRepo(listOf(na("r1")))
        worker(repoB, FakeKlineProvider(mapOf("60" to clean + wildAfterT, "5" to pathHitTp)), cfg(exitAtr = true)).runCycle(now)

        assertNotNull(repoA.updated["r1"])
        assertEquals(repoA.updated["r1"]!!, repoB.updated["r1"]!!, 1e-9, "an after-t candle must not leak into ATR")
    }

    @Test
    fun `forward path excludes a candle whose body extends past the horizon`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val horizonMs = 6 * hour
        val provider = FakeKlineProvider(mapOf("5" to listOf(
            candle(t, high = 101.0, low = 99.0, close = 100.0, interval = "5"),                 // in-window, flat
            candle(t + horizonMs - min5 / 2, high = 101.0, low = 50.0, close = 100.0, interval = "5"), // starts <horizon, CLOSES after ⇒ excluded
        )))
        worker(repo, provider).runCycle(now)
        assertNotNull(repo.updated["r1"], "in-window flat candle ⇒ unresolved, still scored")
        assertTrue(repo.updated["r1"]!! < 0.5, "the post-horizon TP candle must be excluded (no big TP), was ${repo.updated["r1"]}")
    }

    @Test
    fun `forward path includes the candle starting exactly at t`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(candle(t, high = 101.0, low = 96.0, close = 100.0, interval = "5")))) // starts at t, hits TP
        worker(repo, provider).runCycle(now)
        assertTrue(repo.updated["r1"]!! > 1.0, "candle starting exactly at t is in-window (TP), was ${repo.updated["r1"]}")
    }

    @Test
    fun `forward path excludes the in-progress candle that started before t`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(
            candle(t - min5, high = 101.0, low = 50.0, close = 100.0, interval = "5"), // started before t ⇒ excluded
            candle(t, high = 101.0, low = 99.0, close = 100.0, interval = "5"),        // in-window, flat
        )))
        worker(repo, provider).runCycle(now)
        assertTrue(repo.updated["r1"]!! < 0.5, "pre-t candle must be excluded (no TP), was ${repo.updated["r1"]}")
    }

    @Test
    fun `unconfirmed forward candles are excluded`() = runTest {
        val repo = FakeNonActionRepo(listOf(na("r1")))
        val provider = FakeKlineProvider(mapOf("5" to listOf(
            candle(t, high = 101.0, low = 99.0, close = 100.0, interval = "5"),                       // confirmed flat
            candle(t + min5, high = 101.0, low = 50.0, close = 100.0, interval = "5", confirmed = false), // would TP but unconfirmed
        )))
        worker(repo, provider).runCycle(now)
        assertTrue(repo.updated["r1"]!! < 0.5, "unconfirmed candle must be excluded (no TP), was ${repo.updated["r1"]}")
    }

    // ---- fakes ----

    /** In-memory [NonActionRepository] modeling the findUnscored SQL contract faithfully. */
    private class FakeNonActionRepo(seed: List<NonActionRecord>) : NonActionRepository {
        val rows = seed.associateBy { it.id }.toMutableMap()
        val updated = mutableMapOf<String, Double>()
        val updateCount = mutableMapOf<String, Int>()
        val reviewed = mutableListOf<String>()

        override suspend fun save(record: NonActionRecord) { rows[record.id] = record }
        override suspend fun findRecent(limit: Int): List<NonActionRecord> =
            rows.values.sortedByDescending { it.timestamp }.take(limit)

        override suspend fun findUnscored(maturedBefore: Instant, notOlderThan: Instant, limit: Int): List<NonActionRecord> =
            rows.values
                .filter { it.reviewedAt == null && it.timestamp < maturedBefore && it.timestamp >= notOlderThan }
                .sortedBy { it.timestamp }
                .take(limit)

        override suspend fun updateOutcome(id: String, hypotheticalOutcomePercent: Double, reviewedAt: Instant) {
            updated[id] = hypotheticalOutcomePercent
            updateCount[id] = (updateCount[id] ?: 0) + 1
            rows[id]?.let { rows[id] = it.copy(hypotheticalOutcomePercent = hypotheticalOutcomePercent, reviewedAt = reviewedAt) }
        }

        override suspend fun markReviewed(id: String, reviewedAt: Instant) {
            reviewed += id
            rows[id]?.let { rows[id] = it.copy(reviewedAt = reviewedAt) }
        }
    }

    /** Emulates [KlineProvider]: candles per interval, coarsely bounded by start/end (start-time based, like Bybit). */
    private class FakeKlineProvider(
        private val byInterval: Map<String, List<MarketEvent.CandleUpdate>>,
        private val throwForSymbol: String? = null,
    ) : KlineProvider {
        override suspend fun getKlines(
            symbol: String, interval: String, limit: Int, category: String, startTimeMs: Long?, endTimeMs: Long?,
        ): List<MarketEvent.CandleUpdate> {
            if (symbol == throwForSymbol) error("simulated fetch failure for $symbol")
            val all = byInterval[interval] ?: return emptyList()
            return all
                .filter { c ->
                    val ts = c.timestamp.toEpochMilliseconds()
                    (startTimeMs == null || ts >= startTimeMs) && (endTimeMs == null || ts <= endTimeMs)
                }
                .sortedBy { it.timestamp }
                .takeLast(limit)
        }
    }
}
