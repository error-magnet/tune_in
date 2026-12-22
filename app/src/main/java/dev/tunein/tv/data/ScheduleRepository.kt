package dev.tunein.tv.data

import dev.tunein.tv.L
import dev.tunein.tv.schedule.ChannelConfig
import dev.tunein.tv.schedule.ScheduleEntry
import dev.tunein.tv.schedule.Scheduler
import dev.tunein.tv.schedule.StreamOption
import dev.tunein.tv.schedule.StreamPicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds and stores each channel's line-up. Schedules are generated a few hours ahead and
 * persisted, so the channel stays the same however often the app is opened.
 *
 * Every slot that is still to air gets its torrents resolved and pinned at generation time;
 * a movie with no healthy torrent is skipped before it ever reaches the schedule.
 */
class ScheduleRepository(
    private val dir: File,
    private val cinemeta: CinemetaClient,
    private val torrentio: TorrentioClient,
    private val maxStreamSize: () -> Long,
) {
    companion object {
        private const val TAG = "Schedule"
        /** Slots kept planned from "now": the one airing plus the next (enough to prefetch). */
        const val UPCOMING = 2
        /** How far the Schedule screen looks ahead. */
        const val UPCOMING_GUIDE = 8
        private const val KEEP_PAST_MS = 6L * 60 * 60 * 1000
        private const val RECENT_LIMIT = 80
        private const val MAX_SKIPS = 25
    }

    private data class State(
        val genre: String,
        val chainStart: Long,
        val seed: Long,
        var nextDraw: Int,
        val entries: MutableList<ScheduleEntry>,
        val recent: ArrayDeque<String>,
    )

    private val locks = ConcurrentHashMap<Int, Mutex>()
    private val memory = ConcurrentHashMap<Int, State>()

    init {
        dir.mkdirs()
    }

    /** What we already know without touching the network (for the guide). */
    fun cached(ch: ChannelConfig): List<ScheduleEntry> {
        val st = memory[ch.number] ?: load(ch.number)?.also { memory[ch.number] = it }
        return if (st?.genre == ch.key) st.entries.toList() else emptyList()
    }

    /** Returns the schedule, extended so it covers [nowMs] plus a few hours. */
    suspend fun schedule(
        ch: ChannelConfig,
        nowMs: Long = System.currentTimeMillis(),
        upcoming: Int = UPCOMING,
    ): List<ScheduleEntry> =
        withContext(Dispatchers.IO) {
            locks.getOrPut(ch.number) { Mutex() }.withLock {
                var st = memory[ch.number] ?: load(ch.number)
                if (st == null || st.genre != ch.key || st.entries.isEmpty() || st.entries.last().endMs <= nowMs) {
                    val start = Scheduler.broadcastDayStart(nowMs, ZoneId.systemDefault())
                    L.i(TAG, "CH${ch.number}: new chain for ${ch.key} from $start")
                    st = State(
                        genre = ch.key,
                        chainStart = start,
                        seed = Scheduler.chainSeed(ch.number, ch.key, start),
                        nextDraw = 0,
                        entries = mutableListOf(),
                        recent = if (st?.genre == ch.key) st.recent else ArrayDeque(),
                    )
                }
                extend(st, ch, nowMs, upcoming)
                st.entries.removeAll { it.endMs < nowMs - KEEP_PAST_MS }
                memory[ch.number] = st
                save(ch.number, st)
                st.entries.toList()
            }
        }

    private fun extend(st: State, ch: ChannelConfig, nowMs: Long, upcoming: Int) {
        // Usually the line-up is already long enough: don't parse the whole movie list for nothing.
        if (st.entries.count { it.endMs > nowMs } >= upcoming) return
        val movies = cinemeta.pool(ch)
        require(movies.isNotEmpty()) { "No movies found for ${ch.name}" }
        var cursor = st.entries.lastOrNull()?.endMs ?: st.chainStart
        var skips = 0
        while (st.entries.count { it.endMs > nowMs } < upcoming) {
            val exclude = st.recent.toHashSet().apply { st.entries.forEach { add(it.movie.imdbId) } }
            val picked = Scheduler.pick(movies, exclude, st.seed, st.nextDraw++, ch.variety)
            if (picked == null) {
                st.recent.clear()
                continue
            }
            remember(st, picked.imdbId)
            // Slots that already ended don't need real details: skip the network for them.
            val guessEnd = cursor + Scheduler.slotMinutes(picked.runtimeMin) * 60_000L
            val movie = if (cinemeta.needsResolve(picked) && guessEnd <= nowMs) picked
            else cinemeta.resolve(picked)?.takeIf { it.runtimeMin in Scheduler.MIN_RUNTIME_MIN..Scheduler.MAX_RUNTIME_MIN }
            if (movie == null) {
                if (++skips > MAX_SKIPS) error("Couldn't find playable movies for ${ch.name}")
                continue
            }
            val end = cursor + Scheduler.slotMinutes(movie.runtimeMin) * 60_000L
            // Slots that finished before "now" are never played, so they don't need torrents.
            val streams = if (end <= nowMs) emptyList() else resolve(movie.imdbId)
            if (end > nowMs && streams.isEmpty()) {
                L.i(TAG, "skip ${movie.name}: no torrent fits the rules")
                if (++skips > MAX_SKIPS) error("Couldn't find playable torrents for ${ch.name}")
                continue
            }
            if (streams.isNotEmpty()) L.i(TAG, "CH${ch.number} ${movie.name}: ${streams.joinToString { "${it.seeders}p/${it.sizeBytes / 1_048_576}MB" }}")
            st.entries += ScheduleEntry(movie, cursor, end, streams)
            cursor = end
        }
    }

    private fun resolve(imdbId: String): List<StreamOption> =
        try {
            StreamPicker.pick(torrentio.streams(imdbId), maxStreamSize())
        } catch (e: Exception) {
            L.w(TAG, "torrentio failed for $imdbId", e)
            emptyList()
        }

    private fun remember(st: State, id: String) {
        st.recent.remove(id)
        st.recent.addLast(id)
        while (st.recent.size > RECENT_LIMIT) st.recent.removeFirst()
    }

    // ---- persistence -------------------------------------------------------------------

    private fun file(n: Int) = File(dir, "channel_$n.json")

    private fun save(n: Int, st: State) {
        val entries = JSONArray()
        st.entries.forEach { e ->
            val streams = JSONArray()
            e.streams.forEach { s ->
                streams.put(
                    JSONObject().put("hash", s.infoHash).put("idx", s.fileIdx).put("title", s.title)
                        .put("seeders", s.seeders).put("size", s.sizeBytes).put("score", s.score),
                )
            }
            entries.put(
                JSONObject().put("movie", movieToJson(e.movie)).put("start", e.startMs).put("end", e.endMs)
                    .put("streams", streams),
            )
        }
        val o = JSONObject().put("genre", st.genre).put("chainStart", st.chainStart).put("seed", st.seed)
            .put("nextDraw", st.nextDraw).put("entries", entries).put("recent", JSONArray(st.recent.toList()))
        file(n).writeText(o.toString())
    }

    private fun load(n: Int): State? = runCatching {
        val f = file(n)
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        val ents = o.getJSONArray("entries")
        val entries = (0 until ents.length()).map { i ->
            val e = ents.getJSONObject(i)
            val ss = e.getJSONArray("streams")
            ScheduleEntry(
                movie = movieFromJson(e.getJSONObject("movie")),
                startMs = e.getLong("start"),
                endMs = e.getLong("end"),
                streams = (0 until ss.length()).map { j ->
                    val s = ss.getJSONObject(j)
                    StreamOption(
                        s.getString("hash"), s.getInt("idx"), s.optString("title"),
                        s.optInt("seeders"), s.optLong("size"), s.optDouble("score"),
                    )
                },
            )
        }
        val rec = o.getJSONArray("recent")
        State(
            genre = o.getString("genre"),
            chainStart = o.getLong("chainStart"),
            seed = o.getLong("seed"),
            nextDraw = o.getInt("nextDraw"),
            entries = entries.toMutableList(),
            recent = ArrayDeque((0 until rec.length()).map { rec.getString(it) }),
        )
    }.onFailure { L.w(TAG, "bad schedule file for channel $n", it) }.getOrNull()
}
