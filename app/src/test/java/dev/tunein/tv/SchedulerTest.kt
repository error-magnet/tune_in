package dev.tunein.tv

import dev.tunein.tv.schedule.Languages
import dev.tunein.tv.schedule.Movie
import dev.tunein.tv.schedule.Pool
import dev.tunein.tv.schedule.RawStream
import dev.tunein.tv.schedule.Scheduler
import dev.tunein.tv.schedule.StreamPicker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class SchedulerTest {
    private val movies = (0 until 500).map { Movie("tt$it", "Movie $it", "2000", 90 + it % 60, it, "7.0", null) }

    @Test
    fun slotsRoundUpToFiveMinutes() {
        assertEquals(150, Scheduler.slotMinutes(148))
        assertEquals(120, Scheduler.slotMinutes(120))
        assertEquals(Scheduler.slotMinutes(Scheduler.DEFAULT_RUNTIME_MIN), Scheduler.slotMinutes(0))
    }

    @Test
    fun broadcastDayStartsAtSixLocal() {
        val zone = ZoneId.of("Asia/Kolkata")
        val evening = ZonedDateTime.of(2026, 12, 21, 21, 40, 0, 0, zone).toInstant().toEpochMilli()
        val earlyMorning = ZonedDateTime.of(2026, 12, 22, 3, 0, 0, 0, zone).toInstant().toEpochMilli()
        val expected = ZonedDateTime.of(2026, 12, 21, 6, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(expected, Scheduler.broadcastDayStart(evening, zone))
        assertEquals(expected, Scheduler.broadcastDayStart(earlyMorning, zone))
    }

    @Test
    fun picksAreDeterministic() {
        val seed = Scheduler.chainSeed(1, "Action", 123L)
        val a = (0 until 20).map { Scheduler.pick(movies, emptySet(), seed, it)!!.imdbId }
        val b = (0 until 20).map { Scheduler.pick(movies, emptySet(), seed, it)!!.imdbId }
        assertEquals(a, b)
        val other = (0 until 20).map { Scheduler.pick(movies, emptySet(), Scheduler.chainSeed(2, "Action", 123L), it)!!.imdbId }
        assertNotEquals(a, other)
    }

    @Test
    fun exclusionsAreRespected() {
        val exclude = movies.take(499).map { it.imdbId }.toSet()
        assertEquals("tt499", Scheduler.pick(movies, exclude, 42, 0)!!.imdbId)
        assertNull(Scheduler.pick(movies, movies.map { it.imdbId }.toSet(), 42, 0))
    }

    @Test
    fun popularTitlesComeUpMoreOften() {
        val picks = (0 until 5000).map { Scheduler.pick(movies, emptySet(), 7, it)!!.rank }
        val top50 = picks.count { it < 50 }
        val bottom50 = picks.count { it >= 450 }
        assertTrue("top=$top50 bottom=$bottom50", top50 > bottom50 * 4)
        assertTrue("long tail still airs", bottom50 > 0)
    }

    private fun s(q: String, title: String, hash: Char) =
        RawStream("Torrentio\n$q", title, hash.toString().repeat(40), 0, "movie.mkv")

    @Test
    fun streamPickerWantsSmallest720or1080pFromFastSwarms() {
        val streams = listOf(
            s("4k", "Movie 2010 2160p HEVC\n👤 900 💾 20 GB ⚙️ x", 'a'),
            s("1080p", "Movie 2010 1080p BluRay x264\n👤 300 💾 2.5 GB ⚙️ x", 'b'),
            s("1080p", "Movie 2010 1080p BluRay AV1\n👤 900 💾 2 GB ⚙️ x", 'c'),
            s("720p", "Movie 2010 720p x264\n👤 400 💾 1.1 GB ⚙️ x", 'd'),
            s("1080p", "Movie 2010 1080p\n👤 2 💾 2 GB ⚙️ x", 'e'),
            s("CAM", "Movie 2010 CAM\n👤 999 💾 700 MB ⚙️ x", 'f'),
            s("1080p", "Movie 2010 1080p DTS-HD\n👤 300 💾 2.9 GB ⚙️ x", 'g'),
            s("1080p", "Movie 2010 1080p WEB x265\n👤 150 💾 1.4 GB ⚙️ x", 'h'),
            s("1080p", "Movie 2010 1080p WEB\n👤 60 💾 1.2 GB ⚙️ x", 'i'),
            s("1080p", "Movie 2010 1080p BluRay\n👤 900 💾 3.5 GB ⚙️ x", 'j'),
        )
        val picked = StreamPicker.pick(streams)
        // d, h, b have 100+ seeders: smallest first, 720p and 1080p alike. i (60) and g (DTS) are cut.
        assertEquals(listOf('d', 'h', 'b'), picked.map { it.infoHash.first() })
        assertEquals(400, picked.first().seeders)
        assertEquals((1.1 * (1L shl 30)).toLong(), picked.first().sizeBytes)
    }

    @Test
    fun streamPickerSkips4k() {
        val picked = StreamPicker.pick(
            listOf(
                s("720p", "Old Movie 720p\n👤 40 💾 1.0 GB ⚙️ x", 'a'),
                s("4k", "Old Movie 2160p\n👤 40 💾 9 GB ⚙️ x", 'b'),
            ),
        )
        assertEquals(listOf('a'), picked.map { it.infoHash.first() })
    }

    @Test
    fun poolKeepsBestRatedAndFiltersSecondGenre() {
        val popular = listOf(
            Movie("tt1", "Rom only", "2001", 100, 0, "8.5", null, listOf("Romance", "Drama")),
            Movie("tt2", "Romcom ok", "2002", 100, 1, "6.9", null, listOf("Romance", "Comedy")),
            Movie("tt3", "Romcom great", "2003", 100, 2, "7.8", null, listOf("Comedy", "Romance")),
            Movie("tt4", "No rating", "2004", 100, 3, null, null, listOf("Comedy", "Romance")),
        )
        val pool = Pool.build(popular, size = 250, alsoGenre = "Comedy")
        assertEquals(listOf("tt3", "tt2"), pool.map { it.imdbId })
        assertEquals(listOf(0, 1), pool.map { it.rank })
        assertEquals(2, Pool.build(movies, size = 2).size)
    }

    @Test
    fun mixAlternatesPopularAndAcclaimedWithoutDuplicates() {
        fun m(id: String, rating: String) = Movie(id, id, "2000", 100, 0, rating, null)
        val popular = listOf(m("p1", "7.0"), m("both", "8.0"), m("meh", "5.5"), m("p2", "6.5"))
        val acclaimed = listOf(m("both", "8.0"), m("a1", "8.5"), m("a2", "8.2"))
        val pool = Pool.mix(popular, acclaimed, size = 10)
        // "meh" is popular but below 6.2; "both" appears once.
        assertEquals(listOf("p1", "both", "p2", "a1", "a2"), pool.map { it.imdbId })
        assertEquals(listOf(0, 1, 2, 3, 4), pool.map { it.rank })
        assertEquals(3, Pool.mix(popular, acclaimed, size = 3).size)
    }

    @Test
    fun higherVarietySpreadsPicksDeeper() {
        val pool = (0 until 500).map { Movie("tt$it", "M$it", "2000", 100, it, "7.0", null) }
        fun deepShare(variety: Double) =
            (0 until 4000).count { (Scheduler.pick(pool, emptySet(), 7L, it, variety)?.rank ?: 0) >= 250 } / 4000.0
        val narrow = deepShare(Scheduler.RANK_WEIGHT_OFFSET)
        val wide = deepShare(75.0)
        assertTrue("wide=$wide narrow=$narrow", wide > narrow + 0.05)
    }

    @Test
    fun languageFiltersSplitEnglishAndWorldCinema() {
        assertTrue(Languages.ENGLISH.accepts("en"))
        assertTrue(!Languages.ENGLISH.accepts("ja"))
        assertTrue(Languages.WORLD.accepts("ja"))
        assertTrue(Languages.WORLD.accepts("fr"))
        assertTrue(!Languages.WORLD.accepts("en"))
        assertTrue(!Languages.WORLD.accepts("hi")) // no Bollywood
        assertTrue(!Languages.WORLD.accepts("ta"))
        assertTrue(!Languages.WORLD.accepts(null))
    }
}
