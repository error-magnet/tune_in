package dev.tunein.tv.data

import dev.tunein.tv.L
import dev.tunein.tv.schedule.ChannelConfig
import dev.tunein.tv.schedule.ChannelSource
import dev.tunein.tv.schedule.Movie
import dev.tunein.tv.schedule.Pool
import dev.tunein.tv.schedule.Scheduler
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Builds each channel's pool from Cinemeta (the catalog addon Stremio itself uses).
 * Cinemeta lists movies by popularity, 50 per page; we take the popular ones and keep the
 * 250 with the best IMDb rating. Pools are cached on disk for a few days.
 */
class CinemetaClient(
    private val cacheDir: File,
    private val tmdb: TmdbClient,
    private val readAsset: (String) -> String,
) {
    companion object {
        private const val TAG = "Cinemeta"
        // v3-cinemeta.strem.io redirects every catalog request here; going direct halves the round trips.
        private const val BASE = "https://cinemeta-catalogs.strem.io"
        private const val PAGE = 50
        private const val TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val GENRE_DEPTH = 700           // popular titles considered per genre
        private const val GENRE_DEPTH_COMBINED = 1500 // deeper when we also filter by a second genre
        private const val PER_YEAR = 50
        private const val TMDB_PAGES = 20 // per list: 400 most-voted + 400 best-rated -> mixed 500

        /** "148 min" -> 148, "2h 28min" -> 148. */
        fun parseRuntime(s: String?): Int {
            if (s.isNullOrBlank()) return 0
            val h = Regex("""(\d+)\s*h""").find(s)?.groupValues?.get(1)?.toInt() ?: 0
            val m = Regex("""(\d+)\s*min""").find(s)?.groupValues?.get(1)?.toInt()
                ?: if (h == 0) Regex("""\d+""").find(s)?.value?.toInt() ?: 0 else 0
            return h * 60 + m
        }
    }

    private val pages = Executors.newFixedThreadPool(8)

    init {
        cacheDir.mkdirs()
    }

    /**
     * The channel's top-250 pool, best rated first. A cached pool is returned immediately even if
     * it is old (then refreshed in the background), so only the very first tune ever waits for it.
     */
    fun pool(ch: ChannelConfig): List<Movie> {
        val cached = runCatching { readCache(cacheFile(ch)) }.getOrNull()
        if (cached != null && cached.second.isNotEmpty()) {
            if (System.currentTimeMillis() - cached.first > TTL_MS) pages.submit { runCatching { fetchPool(ch) } }
            return cached.second
        }
        return fetchPool(ch)
    }

    /** Pool entries from TMDB need their IMDb id + runtime looked up before scheduling. */
    fun needsResolve(m: Movie) = m.imdbId.startsWith(TmdbClient.ID_PREFIX)

    /** The movie with its IMDb id and runtime filled in; null if it can't be (skip it). */
    fun resolve(m: Movie): Movie? = if (needsResolve(m)) tmdb.resolve(m) else m

    private fun cacheFile(ch: ChannelConfig) = File(cacheDir, "pool_${ch.key}.json")

    private fun fetchPool(ch: ChannelConfig): List<Movie> = synchronized(ch.key.intern()) {
        val cache = cacheFile(ch)
        val cached = runCatching { readCache(cache) }.getOrNull()
        if (cached != null && System.currentTimeMillis() - cached.first < TTL_MS && cached.second.isNotEmpty()) {
            return cached.second
        }
        try {
            val started = System.currentTimeMillis()
            val source = ch.source.let { if (it is ChannelSource.Tmdb && !tmdb.enabled) it.fallback else it }
            if (source is ChannelSource.Tmdb) {
                fun list(sort: String): List<Movie> =
                    (1..TMDB_PAGES).map { p -> pages.submit<List<Movie>> { tmdb.discoverPage("${source.query}&$sort", p) } }
                        .flatMap { runCatching { it.get() }.getOrDefault(emptyList()) }
                val popular = if (source.blend) list("sort_by=vote_count.desc") else emptyList()
                val acclaimed = list("sort_by=vote_average.desc&vote_count.gte=${source.acclaimedMinVotes}")
                // Runtimes aren't known yet (TMDB already filtered on them), so no Scheduler.eligible here.
                val pool = if (source.blend) Pool.mix(popular, acclaimed, source.size)
                else acclaimed.distinctBy { it.imdbId }.take(source.size).mapIndexed { i, m -> m.copy(rank = i) }
                L.i(TAG, "${ch.name}: TMDB ${popular.size} popular + ${acclaimed.size} acclaimed -> pool ${pool.size} in ${System.currentTimeMillis() - started} ms")
                if (pool.isNotEmpty()) writeCache(cache, pool)
                return pool
            }
            val popular = when (val s = source) {
                is ChannelSource.Genre -> s.genres.flatMap { g ->
                    fetchPages("genre=${enc(g)}", if (s.alsoGenre != null) GENRE_DEPTH_COMBINED else GENRE_DEPTH, "top")
                }
                is ChannelSource.Era ->
                    (s.fromYear..s.toYear).map { y -> pages.submit<List<Movie>> { fetchPage("year", "genre=$y", 0) } }
                        .flatMap { runCatching { it.get() }.getOrDefault(emptyList()) }
                is ChannelSource.Fixed -> return fixedList(s)
                is ChannelSource.Tmdb -> emptyList()
            }
            val alsoGenre = (source as? ChannelSource.Genre)?.alsoGenre
            val minYear = (source as? ChannelSource.Genre)?.minYear ?: 0
            val recent = popular.filter { (it.year?.toIntOrNull() ?: 0) >= minYear }
            val pool = Pool.build(Scheduler.eligible(recent), alsoGenre = alsoGenre)
            L.i(TAG, "${ch.name}: ${popular.size} popular -> pool ${pool.size} in ${System.currentTimeMillis() - started} ms")
            if (pool.isNotEmpty()) writeCache(cache, pool)
            pool
        } catch (e: Exception) {
            L.w(TAG, "pool fetch failed for ${ch.name}", e)
            cached?.second ?: throw e
        }
    }

    /** A bundled list is used as-is (in its own order), only filtered for runtime. */
    private fun fixedList(src: ChannelSource.Fixed): List<Movie> {
        val arr = JSONObject(readAsset(src.asset)).getJSONArray("movies")
        val movies = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { o ->
            src.languages.accepts(o.optString("lang").ifBlank { null })
        }.mapIndexed { i, o ->
            Movie(
                imdbId = o.getString("id"),
                name = o.optString("name"),
                year = o.optString("year").ifBlank { null },
                runtimeMin = o.optInt("runtime"),
                rank = i,
                rating = o.optString("rating").ifBlank { null },
                poster = o.optString("poster").ifBlank { null },
            )
        }
        return Scheduler.eligible(movies).mapIndexed { i, m -> m.copy(rank = i) }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun fetchPages(extra: String, count: Int, catalog: String): List<Movie> {
        val futures = (0 until (count + PAGE - 1) / PAGE).map { p ->
            pages.submit<List<Movie>> { fetchPage(catalog, extra, p * PAGE) }
        }
        return futures.flatMap { runCatching { it.get() }.getOrDefault(emptyList()) }
    }

    private fun fetchPage(catalog: String, extra: String, skip: Int): List<Movie> {
        val q = if (skip == 0) extra else "$extra&skip=$skip"
        val metas = JSONObject(Http.get("$BASE/$catalog/catalog/movie/$catalog/$q.json")).optJSONArray("metas") ?: return emptyList()
        return (0 until metas.length()).mapNotNull { i ->
            val m = metas.getJSONObject(i)
            val id = m.optString("imdb_id").ifBlank { m.optString("id") }
            if (!id.startsWith("tt")) return@mapNotNull null
            val genres = m.optJSONArray("genres")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            Movie(
                imdbId = id,
                name = m.optString("name"),
                year = m.optString("year").ifBlank { m.optString("releaseInfo") }.take(4).ifBlank { null },
                runtimeMin = parseRuntime(m.optString("runtime")),
                rank = skip + i,
                rating = m.optString("imdbRating").ifBlank { null },
                poster = m.optString("poster").ifBlank { null },
                genres = genres,
            )
        }
    }

    private fun readCache(f: File): Pair<Long, List<Movie>>? {
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        val arr = o.getJSONArray("movies")
        return o.getLong("fetchedAt") to (0 until arr.length()).map { movieFromJson(arr.getJSONObject(it)) }
    }

    private fun writeCache(f: File, movies: List<Movie>) {
        val arr = JSONArray()
        movies.forEach { arr.put(movieToJson(it)) }
        f.writeText(JSONObject().put("fetchedAt", System.currentTimeMillis()).put("movies", arr).toString())
    }
}

internal fun movieToJson(m: Movie): JSONObject = JSONObject()
    .put("id", m.imdbId).put("name", m.name).put("year", m.year).put("runtime", m.runtimeMin)
    .put("rank", m.rank).put("rating", m.rating).put("poster", m.poster)

internal fun movieFromJson(o: JSONObject) = Movie(
    imdbId = o.getString("id"),
    name = o.optString("name"),
    year = o.optString("year").ifBlank { null },
    runtimeMin = o.optInt("runtime"),
    rank = o.optInt("rank"),
    rating = o.optString("rating").ifBlank { null },
    poster = o.optString("poster").ifBlank { null },
)
