package dev.tunein.tv.schedule

/** A movie in a channel's pool. `rank` is 0 for the best-rated title in the pool. */
data class Movie(
    val imdbId: String,
    val name: String,
    val year: String?,
    val runtimeMin: Int,
    val rank: Int,
    val rating: String?,
    val poster: String?,
    val genres: List<String> = emptyList(),
)

/** One playable torrent for a movie, as offered by Torrentio and ordered by [StreamPicker]. */
data class StreamOption(
    val infoHash: String,
    val fileIdx: Int,
    val title: String,
    val seeders: Int,
    val sizeBytes: Long,
    val score: Double,
)

/** One slot on a channel: the movie, when it airs, and the torrents pinned for it (best first). */
data class ScheduleEntry(
    val movie: Movie,
    val startMs: Long,
    val endMs: Long,
    val streams: List<StreamOption>,
) {
    fun contains(nowMs: Long) = nowMs in startMs until endMs
}

/** Where a channel's movies come from. */
sealed class ChannelSource {
    /** Popular movies of any of [genres] (and, if set, also tagged [alsoGenre]), released from [minYear]. */
    data class Genre(val genres: List<String>, val alsoGenre: String? = null, val minYear: Int = 0) : ChannelSource()

    /** Popular movies released in [fromYear]..[toYear]. */
    data class Era(val fromYear: Int, val toYear: Int) : ChannelSource()

    /**
     * TMDB discover with the filters in [query], blended from two lists: the most-voted films
     * (what people know) and the best-rated films with at least [acclaimedMinVotes] votes
     * (the discoveries). [fallback] is used when no TMDB token is configured.
     */
    data class Tmdb(
        val query: String,
        val fallback: ChannelSource,
        val acclaimedMinVotes: Int = 500,
        /** false: just the best-rated films (no popular half). */
        val blend: Boolean = true,
        val size: Int = Channels.MIX_POOL_SIZE,
    ) : ChannelSource()

    /**
     * A fixed list bundled with the app (assets/[asset]), already in rank order, optionally
     * filtered by each film's original language ("lang" in the asset).
     */
    data class Fixed(val asset: String, val languages: Languages = Languages.ANY) : ChannelSource()
}

enum class Languages {
    ANY,
    ENGLISH,
    /** Not English, and not Indian-language cinema (Hindi, Tamil, Telugu, …). */
    WORLD;

    fun accepts(lang: String?): Boolean = when (this) {
        ANY -> true
        ENGLISH -> lang == null || lang == "en"
        WORLD -> lang != null && lang != "en" && lang !in Channels.INDIAN_LANGUAGES
    }
}

/**
 * [key] identifies the channel's line-up on disk; bump it when the pool or stream rules change
 * so old schedules are thrown away.
 */
data class ChannelConfig(
    val number: Int,
    val name: String,
    val key: String,
    val source: ChannelSource,
    val shortName: String = name, // for the guide's channel column
    /** Pick weight is 1/(rank + variety): higher spreads picks deeper into the pool. */
    val variety: Double = Scheduler.RANK_WEIGHT_OFFSET,
)

object Channels {
    const val POOL_SIZE = 250
    /** Genre channels: 500 films, half well-known hits, half acclaimed discoveries. */
    const val MIX_POOL_SIZE = 500
    private const val MIX_VARIETY = 75.0

    // TMDB filters shared by every channel: feature length, no animation / documentaries / TV movies.
    private const val TMDB_BASE = "with_runtime.gte=70&with_runtime.lte=240&without_genres=16,99,10770"
    // Channels 1–5 are English-language films; everything else goes to World Cinema.
    private const val TMDB_COMMON = "with_original_language=en&$TMDB_BASE"

    /** Left out of World Cinema (no Bollywood or other Indian commercial cinema). */
    val INDIAN_LANGUAGES = setOf("hi", "ta", "te", "ml", "kn", "mr", "bn", "pa", "gu", "or", "as")

    // World Cinema: TMDB can't exclude a language, so list the ones to include (all but English
    // and Indian languages).
    private const val WORLD_LANGUAGES =
        "fr|ja|ko|it|es|de|zh|cn|sv|da|fa|pt|ru|tr|pl|no|nb|fi|nl|el|ar|he|th|hu|cs|ro|is|id|uk|sr|hr|bs|" +
            "et|lt|lv|sk|sl|bg|ka|hy|vi|ca|eu|gl|ga|cy|af|tl|ms|ky|kk|mn|sq|mk|ps|ku|wo|yo|zu|xh|am|sw|bo|km|lo|my|ne|si|ur"
    // Genre channels play films from 1980 on; older ones belong to Classic.
    private const val MODERN_YEAR = 1980
    private const val TMDB_MODERN = "primary_release_date.gte=$MODERN_YEAR-01-01&$TMDB_COMMON"

    val ALL = listOf(
        ChannelConfig(
            1, "Action", "action-v8",
            ChannelSource.Tmdb("with_genres=28&$TMDB_MODERN", ChannelSource.Genre(listOf("Action"), minYear = MODERN_YEAR)),
            variety = MIX_VARIETY,
        ),
        ChannelConfig(
            2, "Romedy", "romedy-v8",
            ChannelSource.Tmdb(
                "with_genres=10749,35&$TMDB_MODERN",
                ChannelSource.Genre(listOf("Romance"), alsoGenre = "Comedy", minYear = MODERN_YEAR),
                acclaimedMinVotes = 300, // the two lists overlap a lot for rom-coms
            ),
            variety = MIX_VARIETY,
        ),
        ChannelConfig(
            3, "Classic", "classic-v7",
            ChannelSource.Tmdb(
                "primary_release_date.lte=${MODERN_YEAR - 1}-12-31&$TMDB_COMMON",
                ChannelSource.Era(1940, MODERN_YEAR - 1),
                acclaimedMinVotes = 300, // older films have fewer votes on TMDB
            ),
            variety = MIX_VARIETY,
        ),
        ChannelConfig(
            4, "Thriller & Mystery", "thrillmyst-v8",
            ChannelSource.Tmdb(
                "with_genres=53|9648&$TMDB_MODERN",
                ChannelSource.Genre(listOf("Thriller", "Mystery"), minYear = MODERN_YEAR),
            ),
            "Thriller/Mystery",
            variety = MIX_VARIETY,
        ),
        ChannelConfig(5, "IMDb Top 250", "imdb250-v3", ChannelSource.Fixed("imdb_top250.json", Languages.ENGLISH), "Top 250"),
        ChannelConfig(
            6, "World Cinema", "world-v1",
            ChannelSource.Tmdb(
                "with_original_language=$WORLD_LANGUAGES&$TMDB_BASE",
                fallback = ChannelSource.Fixed("imdb_top250.json", Languages.WORLD),
                acclaimedMinVotes = 1000,
                blend = false,
                size = POOL_SIZE,
            ),
            "World",
        ),
    )
}

/**
 * Turns a popularity-ordered catalog into a channel's "top 250": keep well-known titles,
 * re-rank them by IMDb rating, and keep the best [size].
 */
object Pool {
    /** Popular films below this rating are left out (well-known isn't enough on its own). */
    const val MIN_POPULAR_RATING = 6.2

    /**
     * Alternate between [popular] (most-voted first) and [acclaimed] (best-rated first), skipping
     * duplicates, so known hits and discoveries share every part of the ranking.
     */
    fun mix(popular: List<Movie>, acclaimed: List<Movie>, size: Int = Channels.MIX_POOL_SIZE): List<Movie> {
        val a = popular.filter { (it.rating?.toDoubleOrNull() ?: 0.0) >= MIN_POPULAR_RATING }.iterator()
        val b = acclaimed.filter { (it.rating?.toDoubleOrNull() ?: 0.0) > 0 }.iterator()
        val seen = HashSet<String>()
        val out = ArrayList<Movie>(size)
        var fromA = true
        while (out.size < size && (a.hasNext() || b.hasNext())) {
            val src = if ((fromA && a.hasNext()) || !b.hasNext()) a else b
            fromA = !fromA
            while (src.hasNext()) {
                val m = src.next()
                if (seen.add(m.imdbId)) { out += m.copy(rank = out.size); break }
            }
        }
        return out
    }

    fun build(popular: List<Movie>, size: Int = Channels.POOL_SIZE, alsoGenre: String? = null): List<Movie> =
        popular.asSequence()
            .filter { alsoGenre == null || it.genres.any { g -> g.equals(alsoGenre, ignoreCase = true) } }
            .filter { (it.rating?.toDoubleOrNull() ?: 0.0) > 0 }
            .distinctBy { it.imdbId }
            .sortedByDescending { it.rating!!.toDouble() }
            .take(size)
            .mapIndexed { i, m -> m.copy(rank = i) }
            .toList()
}
