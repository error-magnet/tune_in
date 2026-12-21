package dev.tunein.tv.torrent

import dev.tunein.tv.L
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream

/**
 * Local HTTP server (127.0.0.1 only) that exposes a torrent file with byte-range support,
 * exactly like Stremio's `localhost:11470/{infoHash}/{fileIdx}`. The player just sees a URL.
 */
class StreamServer(private val engine: TorrentEngine) : NanoHTTPD("127.0.0.1", 0) {
    companion object {
        private const val TAG = "StreamServer"
    }

    fun ensureStarted() {
        if (!isAlive) start(SOCKET_READ_TIMEOUT, true)
    }

    fun url(stream: TorrentStream): String {
        ensureStarted()
        return "http://127.0.0.1:$listeningPort/${stream.infoHash}/${stream.fileIdx}"
    }

    override fun serve(session: IHTTPSession): Response {
        val parts = session.uri.trim('/').split('/')
        if (parts.size != 2) return text(Response.Status.NOT_FOUND, "not found")
        val stream = engine.get(parts[0]) ?: return text(Response.Status.NOT_FOUND, "unknown torrent")
        if (!stream.awaitReady(30_000)) return text(Response.Status.SERVICE_UNAVAILABLE, "no metadata yet")

        val size = stream.fileSize
        val mime = mimeFor(stream.fileName)
        val range = session.headers["range"]
        var start = 0L
        var end = size - 1
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty()) {
                // suffix range: last N bytes
                start = (size - (b.toLongOrNull() ?: 0)).coerceAtLeast(0)
            } else {
                start = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, size - 1)
            }
            if (start >= size) {
                return text(Response.Status.RANGE_NOT_SATISFIABLE, "").apply {
                    addHeader("Content-Range", "bytes */$size")
                }
            }
        }
        val length = end - start + 1
        val status = if (range != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        L.i(TAG, "${session.method} ${stream.infoHash.take(8)} $start-$end/$size")
        val body: InputStream = if (session.method == Method.HEAD) "".byteInputStream()
        else TorrentInputStream(stream, start, end)
        return newFixedLengthResponse(status, mime, body, length).apply {
            addHeader("Accept-Ranges", "bytes")
            if (range != null) addHeader("Content-Range", "bytes $start-$end/$size")
        }
    }

    private fun text(status: Response.Status, msg: String) = newFixedLengthResponse(status, MIME_PLAINTEXT, msg)

    private fun mimeFor(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        else -> "video/x-matroska"
    }
}

private class TorrentInputStream(
    private val stream: TorrentStream,
    start: Long,
    private val endInclusive: Long,
) : InputStream() {
    private var pos = start
    private val one = ByteArray(1)

    override fun read(): Int = if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos > endInclusive) return -1
        val want = minOf(len.toLong(), endInclusive - pos + 1).toInt()
        val n = stream.read(pos, b, off, want)
        if (n > 0) pos += n
        return n
    }

    override fun available(): Int = 0
}
