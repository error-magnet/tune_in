package dev.tunein.tv.data

import dev.tunein.tv.schedule.RawStream
import org.json.JSONObject

/** Torrentio maps an IMDb id to torrents (infoHash + file index). It hosts nothing itself. */
class TorrentioClient {
    companion object {
        private const val BASE = "https://torrentio.strem.fun"
    }

    fun streams(imdbId: String): List<RawStream> {
        val body = Http.get("$BASE/stream/movie/$imdbId.json", timeoutMs = 20_000)
        val arr = JSONObject(body).optJSONArray("streams") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val s = arr.getJSONObject(i)
            val hash = s.optString("infoHash")
            if (hash.length != 40) return@mapNotNull null
            RawStream(
                name = s.optString("name"),
                title = s.optString("title"),
                infoHash = hash,
                fileIdx = if (s.has("fileIdx")) s.optInt("fileIdx") else -1,
                filename = s.optJSONObject("behaviorHints")?.optString("filename")?.ifBlank { null },
            )
        }
    }
}
