package dev.tunein.tv.schedule

/** A raw Torrentio stream: `name` is e.g. "Torrentio\n1080p", `title` holds release name, seeders and size. */
data class RawStream(
    val name: String,
    val title: String,
    val infoHash: String,
    val fileIdx: Int,
    val filename: String?,
)

/**
 * Picks torrents that start fast and play on a TV:
 *  - 720p or 1080p (treated the same), under 3 GB, at least 30 seeders.
 *  - Smaller files win: less to download, quicker to join mid-movie. Swarms with 100+ seeders
 *    are "fast enough" and come first; thinner swarms (30–99 seeders) only after them.
 *  - Formats TVs struggle with (AV1, Dolby Vision, remux, XviD, CAM…) are dropped;
 *    DTS/TrueHD audio and multi-movie packs go to the back.
 */
object StreamPicker {
    const val MIN_SEEDERS = 30 // below this, swarms are too thin to start quickly
    const val FAST_SWARM = 100
    const val MIN_SIZE = 400L * 1024 * 1024 // below this it's usually a fake or a sample
    const val DEFAULT_MAX_SIZE = 3L * 1024 * 1024 * 1024
    const val KEEP = 3

    private val seedersRe = Regex("""👤\s*(\d+)""")
    private val sizeRe = Regex("""💾\s*([\d.]+)\s*(TB|GB|MB|KB)""", RegexOption.IGNORE_CASE)
    private val rejectRe = Regex(
        """\b(CAM|HDCAM|TS|HDTS|TELESYNC|TC|SCR|SCREENER|AV1|REMUX|3D|XVID|DIVX|DV|DOVI|DOLBY[ .]?VISION)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val heavyAudioRe = Regex("""\b(DTS|TRUEHD|ATMOS)\b""", RegexOption.IGNORE_CASE)
    private val packRe = Regex("""\b(COLLECTION|TRILOGY|PACK|DUOLOGY|SAGA)\b""", RegexOption.IGNORE_CASE)
    private val goodContainerRe = Regex("""\.(mkv|mp4|m4v|webm)$""", RegexOption.IGNORE_CASE)

    fun seeders(title: String): Int = seedersRe.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun sizeBytes(title: String): Long {
        val m = sizeRe.find(title) ?: return 0
        val n = m.groupValues[1].toDoubleOrNull() ?: return 0
        val mult = when (m.groupValues[2].uppercase()) {
            "TB" -> 1L shl 40
            "GB" -> 1L shl 30
            "MB" -> 1L shl 20
            else -> 1L shl 10
        }
        return (n * mult).toLong()
    }

    fun quality(name: String): String = name.substringAfter('\n', "").trim().split(' ').firstOrNull().orEmpty()

    private class Candidate(val raw: RawStream, val release: String, val seeders: Int, val size: Long, val q: String) {
        val heavyAudio = heavyAudioRe.containsMatchIn(release)
        val pack = packRe.containsMatchIn(release)
        val fast = seeders >= FAST_SWARM
    }

    private fun candidate(s: RawStream, maxSize: Long): Candidate? {
        val release = s.title.substringBefore('\n')
        val c = Candidate(s, release, seeders(s.title), sizeBytes(s.title), quality(s.name).lowercase())
        if (c.seeders < MIN_SEEDERS) return null
        if (c.size < MIN_SIZE || c.size > maxSize) return null
        if (rejectRe.containsMatchIn(release)) return null
        if (s.filename != null && !goodContainerRe.containsMatchIn(s.filename)) return null
        return c
    }

    private val order: Comparator<Candidate> = compareBy<Candidate>(
        { it.heavyAudio },
        { it.pack },
        { !it.fast },                               // fast swarms first…
        { it.size },                                // …then the smallest file
        { -it.seeders },
    )

    fun pick(streams: List<RawStream>, maxSize: Long = DEFAULT_MAX_SIZE): List<StreamOption> {
        val all = streams.mapNotNull { candidate(it, maxSize) }.distinctBy { it.raw.infoHash.lowercase() }
        val chosen = all.filter { it.q == "1080p" || it.q == "720p" }.sortedWith(order).take(KEEP)
        return chosen.mapIndexed { i, c ->
            StreamOption(
                infoHash = c.raw.infoHash.lowercase(),
                fileIdx = c.raw.fileIdx,
                title = c.release,
                seeders = c.seeders,
                sizeBytes = c.size,
                score = (KEEP - i).toDouble(),
            )
        }
    }
}
