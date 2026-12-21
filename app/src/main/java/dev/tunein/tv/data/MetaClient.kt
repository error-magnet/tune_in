package dev.tunein.tv.data

import dev.tunein.tv.L
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** What the panels show about a film besides its title. */
data class MovieInfo(val description: String, val directors: List<String>, val cast: List<String>) {
    /** "Dir. James Cameron · Arnold Schwarzenegger, Linda Hamilton" */
    fun crew(maxCast: Int = 3): String = listOfNotNull(
        directors.takeIf { it.isNotEmpty() }?.let { "Dir. " + it.take(2).joinToString(", ") },
        cast.takeIf { it.isNotEmpty() }?.take(maxCast)?.joinToString(", "),
    ).joinToString("  ·  ")
}

/**
 * Description, director and cast from Cinemeta's meta endpoint (works for any IMDb id, no key).
 * Kept forever on disk: a film's synopsis doesn't change.
 */
class MetaClient(private val dir: File) {
    private val mem = ConcurrentHashMap<String, MovieInfo>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    init {
        dir.mkdirs()
    }

    private fun file(id: String) = File(dir, "$id.json")

    /** Only what's already known; never touches the network. */
    fun cached(imdbId: String): MovieInfo? = mem[imdbId] ?: runCatching {
        val f = file(imdbId)
        if (!f.exists()) null else fromJson(JSONObject(f.readText())).also { mem[imdbId] = it }
    }.getOrNull()

    /** Blocking fetch (call off the main thread). */
    fun get(imdbId: String): MovieInfo? {
        if (!imdbId.startsWith("tt")) return null
        cached(imdbId)?.let { return it }
        if (imdbId in missing) return null
        return try {
            val m = JSONObject(Http.get("https://v3-cinemeta.strem.io/meta/movie/$imdbId.json", 10_000)).getJSONObject("meta")
            val info = MovieInfo(
                description = unescape(m.optString("description").trim()),
                directors = strings(m.optJSONArray("director")),
                cast = strings(m.optJSONArray("cast")),
            )
            mem[imdbId] = info
            file(imdbId).writeText(toJson(info).toString())
            info
        } catch (e: Exception) {
            L.w("Meta", "no meta for $imdbId: ${e.message}")
            missing += imdbId
            null
        }
    }

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { unescape(a.getString(it)) }

    /** Cinemeta sometimes sends HTML entities ("Shin&apos;ichi"). */
    private fun unescape(s: String): String =
        if ('&' !in s) s else android.text.Html.fromHtml(s, android.text.Html.FROM_HTML_MODE_LEGACY).toString()

    private fun toJson(i: MovieInfo) = JSONObject().put("description", i.description)
        .put("director", JSONArray(i.directors)).put("cast", JSONArray(i.cast))

    private fun fromJson(o: JSONObject) =
        MovieInfo(unescape(o.optString("description")), strings(o.optJSONArray("director")), strings(o.optJSONArray("cast")))
}
