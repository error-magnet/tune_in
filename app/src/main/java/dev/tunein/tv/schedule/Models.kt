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

    /** TMDB discover with [query]; [fallback] is used when no TMDB token is configured. */
    data class Tmdb(val query: String, val fallback: ChannelSource) : ChannelSource()

    /** A fixed list bundled with the app (assets/[asset]), already in rank order. */
    data class Fixed(val asset: String) : ChannelSource()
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
    val shortName: String = name, // for the on-screen button row
)

object Channels {
    const val POOL_SIZE = 250

    // TMDB: most-voted films (popular and enduring) in the category; Pool.build keeps the best-rated 250.
    private const val TMDB_COMMON = "sort_by=vote_count.desc&with_runtime.gte=70&with_runtime.lte=240"
    // Genre channels play films from 1980 on; older ones belong to Classic.
    private const val MODERN_YEAR = 1980
    private const val TMDB_MODERN = "primary_release_date.gte=$MODERN_YEAR-01-01&$TMDB_COMMON"

    val ALL = listOf(
        ChannelConfig(
            1, "Action", "action-v6",
            ChannelSource.Tmdb("with_genres=28&$TMDB_MODERN", ChannelSource.Genre(listOf("Action"), minYear = MODERN_YEAR)),
        ),
        ChannelConfig(
            2, "Romedy", "romedy-v6",
            ChannelSource.Tmdb(
                "with_genres=10749,35&$TMDB_MODERN",
                ChannelSource.Genre(listOf("Romance"), alsoGenre = "Comedy", minYear = MODERN_YEAR),
            ),
        ),
        ChannelConfig(
            3, "Classic", "classic-v5",
            ChannelSource.Tmdb("primary_release_date.lte=${MODERN_YEAR - 1}-12-31&$TMDB_COMMON", ChannelSource.Era(1940, MODERN_YEAR - 1)),
        ),
        ChannelConfig(
            4, "Thriller & Mystery", "thrillmyst-v6",
            ChannelSource.Tmdb(
                "with_genres=53|9648&$TMDB_MODERN",
                ChannelSource.Genre(listOf("Thriller", "Mystery"), minYear = MODERN_YEAR),
            ),
            "Thriller/Mystery",
        ),
        ChannelConfig(5, "IMDb Top 250", "imdb250-v2", ChannelSource.Fixed("imdb_top250.json"), "Top 250"),
    )
}

/**
 * Turns a popularity-ordered catalog into a channel's "top 250": keep well-known titles,
 * re-rank them by IMDb rating, and keep the best [size].
 */
object Pool {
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
