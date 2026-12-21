package dev.tunein.tv.data

import dev.tunein.tv.L
import dev.tunein.tv.schedule.Movie
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * TMDB: much better curated lists than Cinemeta (vote counts let us pick films people actually
 * know). Discover gives TMDB ids; the IMDb id (which Torrentio needs) and runtime come from the
 * details call, made only for movies that actually get scheduled, and cached on disk.
 */
class TmdbClient(private val token: String, cacheDir: File) {
    companion object {
        private const val TAG = "Tmdb"
        private const val BASE = "https://api.themoviedb.org/3"
        const val ID_PREFIX = "tmdb:"
    }

    data class Details(val imdbId: String?, val runtimeMin: Int)

    private val detailsFile = File(cacheDir, "tmdb_details.json").also { cacheDir.mkdirs() }
    private val details = ConcurrentHashMap<Int, Details>().apply {
        runCatching {
            val o = JSONObject(detailsFile.readText())
            o.keys().forEach { k -> o.getJSONObject(k).let { put(k.toInt(), Details(it.optString("imdb").ifBlank { null }, it.optInt("runtime"))) } }
        }
    }

    val enabled get() = token.isNotBlank()

    private fun get(path: String): JSONObject {
        val conn = URL("$BASE$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/json")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("TMDB HTTP $code for ${path.substringBefore('?')}")
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /** One page (20 results) of /discover/movie with the given query. */
    fun discoverPage(query: String, page: Int): List<Movie> {
        val results = get("/discover/movie?include_adult=false&language=en-US&$query&page=$page").optJSONArray("results")
            ?: return emptyList()
        return (0 until results.length()).map { i ->
            val m = results.getJSONObject(i)
            Movie(
                imdbId = ID_PREFIX + m.getInt("id"),
                name = m.optString("title"),
                year = m.optString("release_date").take(4).ifBlank { null },
                runtimeMin = 0, // filled in by [resolve]
                rank = (page - 1) * 20 + i,
                rating = m.optDouble("vote_average").takeIf { it > 0 }?.let { "%.1f".format(it) },
                poster = m.optString("poster_path").ifBlank { null }?.let { "https://image.tmdb.org/t/p/w342$it" },
            )
        }
    }

    /** Swap a TMDB pool entry for the real IMDb id and runtime. Null if TMDB has no IMDb id. */
    fun resolve(m: Movie): Movie? {
        if (!m.imdbId.startsWith(ID_PREFIX)) return m
        val id = m.imdbId.removePrefix(ID_PREFIX).toInt()
        val d = details[id] ?: runCatching {
            val o = get("/movie/$id")
            Details(o.optString("imdb_id").ifBlank { null }, o.optInt("runtime")).also {
                details[id] = it
                saveDetails()
            }
        }.onFailure { L.w(TAG, "details failed for $id", it) }.getOrNull() ?: return null
        val imdb = d.imdbId?.takeIf { it.startsWith("tt") } ?: return null
        return m.copy(imdbId = imdb, runtimeMin = d.runtimeMin)
    }

    @Synchronized
    private fun saveDetails() {
        val o = JSONObject()
        details.forEach { (k, v) -> o.put(k.toString(), JSONObject().put("imdb", v.imdbId).put("runtime", v.runtimeMin)) }
        runCatching { detailsFile.writeText(o.toString()) }
    }
}
