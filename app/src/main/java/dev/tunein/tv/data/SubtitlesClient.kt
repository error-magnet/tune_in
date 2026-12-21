package dev.tunein.tv.data

import dev.tunein.tv.L
import org.json.JSONObject
import java.net.URLEncoder

/**
 * English subtitles from OpenSubtitles via Stremio's OpenSubtitles addon. Used when the
 * torrent has no English subtitle track of its own.
 *
 * Results that match our exact file (by OpenSubtitles hash) are in sync by definition; failing
 * that we prefer subtitles made for the same release type/group, and never ones for CAM/TS rips.
 */
class SubtitlesClient {
    companion object {
        private const val TAG = "Subtitles"
        private const val BASE = "https://opensubtitles-v3.strem.io"
        private val BAD_SOURCE = Regex("""\b(CAM|HDCAM|TS|HDTS|TELESYNC|TC|SCR|SCREENER)\b""", RegexOption.IGNORE_CASE)
        private val TOKEN = Regex("""[A-Za-z0-9]+""")
        private val NOISE = setOf("mkv", "mp4", "the", "and", "of", "a", "en", "eng", "english", "srt")
    }

    fun english(imdbId: String, fileName: String, fileSize: Long, hash: String?): String? = try {
        val extra = buildList {
            if (hash != null) add("videoHash=$hash")
            add("videoSize=$fileSize")
            add("filename=${URLEncoder.encode(fileName, "UTF-8")}")
        }.joinToString("&")
        val body = Http.get("$BASE/subtitles/movie/$imdbId/$extra.json")
        val subs = JSONObject(body).optJSONArray("subtitles")
        val ours = TOKEN.findAll(fileName.lowercase()).map { it.value }.filter { it !in NOISE && it.length > 1 }.toSet()
        var best: String? = null
        var bestScore = Int.MIN_VALUE
        for (i in 0 until (subs?.length() ?: 0)) {
            val s = subs!!.getJSONObject(i)
            if (s.optString("lang") !in setOf("eng", "en")) continue
            val release = s.optString("movieReleaseName") + " " + s.optString("subtitleFileName") + " " + s.optString("releaseFormat")
            var score = 0
            if (s.optString("m") == "h") score += 1000                  // exact file match
            if (BAD_SOURCE.containsMatchIn(release)) score -= 500
            val theirs = TOKEN.findAll(release.lowercase()).map { it.value }.toSet()
            score += 10 * ours.count { it in theirs }                   // same group / source / resolution
            if (score > bestScore) {
                bestScore = score
                best = s.optString("url").ifBlank { null }
            }
        }
        L.i(TAG, "$imdbId: ${subs?.length() ?: 0} subtitles, best score $bestScore")
        best
    } catch (e: Exception) {
        L.w(TAG, "subtitle lookup failed for $imdbId", e)
        null
    }
}
