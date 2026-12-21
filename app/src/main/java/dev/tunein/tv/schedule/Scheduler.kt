package dev.tunein.tv.schedule

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.ceil
import kotlin.random.Random

/**
 * Pure scheduling logic (no Android, no network) so it can be unit-tested on the JVM.
 *
 * v1 algorithm:
 *  - A channel's schedule is a chain of movies. A new chain starts at the most recent
 *    "broadcast day" start (06:00 local), so opening the app at 21:40 drops you into
 *    whatever has been "airing" since 06:00 — it feels live.
 *  - Draw i of a chain uses Random(chainSeed, i): the same channel + genre + day always
 *    produces the same line-up.
 *  - Picks are weighted towards popular titles (weight = 1 / (rank + 25)), so the top of
 *    the list airs more often but the long tail still shows up.
 *  - Recently aired titles are excluded so the channel doesn't repeat itself.
 */
object Scheduler {
    const val BROADCAST_DAY_START_HOUR = 6
    const val SLOT_ROUNDING_MIN = 5
    const val DEFAULT_RUNTIME_MIN = 110
    const val MIN_RUNTIME_MIN = 70
    const val MAX_RUNTIME_MIN = 240
    const val RANK_WEIGHT_OFFSET = 25.0

    /** Slot length: runtime rounded up to the next 5 minutes, so slots start on tidy times. */
    fun slotMinutes(runtimeMin: Int): Int {
        val rt = if (runtimeMin <= 0) DEFAULT_RUNTIME_MIN else runtimeMin
        return (ceil(rt / SLOT_ROUNDING_MIN.toDouble()) * SLOT_ROUNDING_MIN).toInt()
    }

    /** Start of the broadcast day (06:00 local) that contains [nowMs]. */
    fun broadcastDayStart(nowMs: Long, zone: ZoneId): Long {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        var start = now.with(LocalTime.of(BROADCAST_DAY_START_HOUR, 0))
        if (start.isAfter(now)) start = start.minusDays(1)
        return start.toInstant().toEpochMilli()
    }

    fun chainSeed(channelNumber: Int, genre: String, chainStartMs: Long): Long {
        var h = 1125899906842597L
        for (c in "$channelNumber|$genre|$chainStartMs") h = 31 * h + c.code
        return h
    }

    /** Movies we are willing to schedule at all. */
    fun eligible(movies: List<Movie>): List<Movie> =
        movies.filter { it.runtimeMin in MIN_RUNTIME_MIN..MAX_RUNTIME_MIN }

    /**
     * Weighted random pick for draw number [draw] of a chain. Deterministic for a given
     * (seed, draw, candidates, exclude). Returns null if everything is excluded.
     */
    fun pick(candidates: List<Movie>, exclude: Set<String>, seed: Long, draw: Int, variety: Double = RANK_WEIGHT_OFFSET): Movie? {
        val pool = candidates.filter { it.imdbId !in exclude }
        if (pool.isEmpty()) return null
        val weights = DoubleArray(pool.size) { 1.0 / (pool[it].rank + variety) }
        val total = weights.sum()
        var r = Random(seed * 6364136223846793005L + draw).nextDouble() * total
        for (i in pool.indices) {
            r -= weights[i]
            if (r <= 0) return pool[i]
        }
        return pool.last()
    }

    fun entryAt(entries: List<ScheduleEntry>, nowMs: Long): ScheduleEntry? =
        entries.firstOrNull { it.contains(nowMs) }

    fun nextAfter(entries: List<ScheduleEntry>, entry: ScheduleEntry): ScheduleEntry? =
        entries.firstOrNull { it.startMs >= entry.endMs }
}
