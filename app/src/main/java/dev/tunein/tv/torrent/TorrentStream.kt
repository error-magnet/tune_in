package dev.tunein.tv.torrent

import dev.tunein.tv.L
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentHandle
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Random access to one file inside a torrent, fetching pieces on demand.
 *
 * Piece strategy (same idea as Stremio's engine, tuned for joining mid-movie):
 *  - Head and tail of the file first: containers keep their index there (MKV cues, MP4 moov).
 *  - At the same time, a band around the *estimated* byte position of the live offset, so the
 *    data is already arriving by the time the player has parsed the index and seeks.
 *  - Then a window ahead of the playhead: the next few pieces get deadlines (fetched in order
 *    from the fastest peers), the rest of the window high priority.
 *  - Every other piece stays at priority 0 and is never downloaded.
 */
class TorrentStream(
    val infoHash: String,
    private val requestedFileIdx: Int,
    private val session: SessionManager,
    private val saveDir: File,
) {
    companion object {
        private const val TAG = "TorrentStream"
        private const val HEAD_BYTES = 4L * 1024 * 1024
        private const val TAIL_BYTES = 4L * 1024 * 1024
        private const val WINDOW_BYTES = 32L * 1024 * 1024
        private const val HINT_BYTES = 24L * 1024 * 1024
        private const val DEADLINE_PIECES = 4
        private const val START_PIECES = 2 // pieces at the live position the player needs before it starts
        private const val READ_WAIT_MS = 45_000L
    }

    /**
     * Where we are on the way to the first picture:
     *  1 = finding sources (waiting for the torrent's file list),
     *  2 = reading the file's header and index (head + tail pieces),
     *  3 = fetching the first pieces at the live position ([needBytes] is 0 until the player asks for them).
     */
    data class Startup(val stage: Int, val haveBytes: Long, val needBytes: Long, val peers: Int, val rate: Int)

    @Volatile var handle: TorrentHandle? = null
        private set
    @Volatile private var closed = false
    private val addedAt = System.currentTimeMillis()
    private var loggedFirstData = false

    // Filled once metadata is known.
    var fileIdx = -1; private set
    var fileSize = 0L; private set
    var fileName = ""; private set
    private var fileOffset = 0L
    private var pieceLen = 1
    private var firstPiece = 0
    private var lastPiece = 0
    private lateinit var path: File
    private var channel: FileChannel? = null
    private var pinned: Set<Int> = emptySet()        // head + tail pieces
    private var window = IntRange.EMPTY               // current playhead window
    private var hintBand = IntRange.EMPTY             // guessed live-position pieces, fetched before the player asks
    private var pendingHint = -1.0
    private val lock = Any()

    val isReady get() = fileSize > 0

    /** Wait (blocking) for torrent metadata, then set up piece priorities. */
    fun awaitReady(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed && System.currentTimeMillis() < deadline) {
            if (isReady) return true
            val h = handle ?: session.find(Sha1Hash.parseHex(infoHash))?.also { handle = it }
            if (h != null && h.isValid && h.status().hasMetadata()) {
                synchronized(lock) { if (!isReady) init(h) }
                return true
            }
            Thread.sleep(150)
        }
        return isReady
    }

    private fun init(h: TorrentHandle) {
        val ti = h.torrentFile()
        val fs = ti.files()
        // Torrentio's fileIdx is usually right; fall back to the largest file.
        fileIdx = if (requestedFileIdx in 0 until fs.numFiles()) requestedFileIdx
        else (0 until fs.numFiles()).maxBy { fs.fileSize(it) }
        fileSize = fs.fileSize(fileIdx)
        fileOffset = fs.fileOffset(fileIdx)
        fileName = fs.fileName(fileIdx)
        pieceLen = ti.pieceLength()
        firstPiece = (fileOffset / pieceLen).toInt()
        lastPiece = ((fileOffset + fileSize - 1) / pieceLen).toInt()
        path = File(saveDir, fs.filePath(fileIdx))

        // Mark only our file as wanted (so its data goes into the real file, not a .parts file),
        // then override every piece to 0 and request just what we need.
        h.prioritizeFiles(Array(fs.numFiles()) { if (it == fileIdx) Priority.DEFAULT else Priority.IGNORE })
        h.prioritizePieces(Array(ti.numPieces()) { Priority.IGNORE })

        val headEnd = minOf(lastPiece, pieceOf(minOf(fileSize - 1, HEAD_BYTES)))
        val tailStart = maxOf(firstPiece, pieceOf(maxOf(0, fileSize - TAIL_BYTES)))
        pinned = ((firstPiece..headEnd) + (tailStart..lastPiece)).toSet()
        pinned.forEachIndexed { i, p -> h.setPieceDeadline(p, 200 + i * 100) }
        val st = h.status()
        L.i(
            TAG,
            "${infoHash.take(8)} metadata after ${System.currentTimeMillis() - addedAt} ms: $fileName " +
                "${fileSize / 1_048_576} MB, piece ${pieceLen / 1024} KB, peers ${st.numPeers()}",
        )
        if (pendingHint >= 0) applyHint(h, pendingHint)
    }

    private fun pieceOf(fileOffsetBytes: Long) = ((fileOffset + fileOffsetBytes) / pieceLen).toInt()

    /**
     * We know roughly where in the file the live position is (fraction of the runtime). Start
     * fetching around there straight away instead of waiting for the player to ask.
     */
    fun hintPosition(fraction: Double) {
        if (fraction <= 0.01) return
        synchronized(lock) {
            val h = handle
            if (!isReady || h == null) { pendingHint = fraction; return }
            applyHint(h, fraction)
        }
    }

    private fun applyHint(h: TorrentHandle, fraction: Double) {
        val center = (fileSize * fraction.coerceIn(0.0, 1.0)).toLong()
        val from = pieceOf((center - HINT_BYTES / 2).coerceAtLeast(0))
        val to = pieceOf((center + HINT_BYTES / 2).coerceAtMost(fileSize - 1))
        for (p in from..to) if (p !in pinned) h.piecePriority(p, Priority.SIX)
        hintBand = from..to
        L.i(TAG, "${infoHash.take(8)} hint ${"%.3f".format(fraction)} -> pieces $from..$to")
    }

    /** Move the download window so it starts at [piece]. */
    private fun ensureWindow(piece: Int) {
        val h = handle ?: return
        synchronized(lock) {
            if (piece in pinned) return                     // head/tail reads don't move the playhead
            if (!window.isEmpty() && window.first == piece) return
            // Before seeking to the live position, players read a little near the start of the file.
            // That isn't the playhead: fetch just what it asks for and keep the guess going.
            val probing = !hintBand.isEmpty() && piece < firstPiece + (hintBand.first - firstPiece) / 2
            val n = if (probing) DEADLINE_PIECES
            else (WINDOW_BYTES / pieceLen).toInt().coerceIn(DEADLINE_PIECES + 2, 100)
            val next = piece..minOf(lastPiece, piece + n)
            val jumped = window.isEmpty() || piece !in window
            if (jumped) {
                // A seek: stop chasing the old window (but keep anything already downloading at low priority).
                for (p in window) if (p !in next && p !in pinned && !h.havePiece(p)) {
                    h.resetPieceDeadline(p)
                    h.piecePriority(p, Priority.LOW)
                }
            }
            // The guess was wrong: stop spending bandwidth on it (keep whatever overlaps the real window).
            if (!probing && !hintBand.isEmpty() && piece !in hintBand) {
                for (p in hintBand) if (p !in next && p !in pinned && !h.havePiece(p)) h.piecePriority(p, Priority.IGNORE)
                L.i(TAG, "${infoHash.take(8)} hint missed (wanted $piece, guessed ${hintBand.first}..${hintBand.last})")
            }
            if (!probing) hintBand = IntRange.EMPTY
            for ((i, p) in next.withIndex()) {
                if (h.havePiece(p)) continue
                if (i < DEADLINE_PIECES) h.setPieceDeadline(p, 100 + i * 300) else h.piecePriority(p, Priority.SIX)
            }
            window = next
        }
    }

    /**
     * Read up to [len] bytes at [offset] within the file, blocking until the data is downloaded.
     * Returns -1 at end of file.
     */
    fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (offset >= fileSize) return -1
        val h = handle ?: throw IOException("torrent gone")
        val piece = pieceOf(offset)
        ensureWindow(piece)
        val until = System.currentTimeMillis() + READ_WAIT_MS
        var sleep = 15L
        while (!h.havePiece(piece)) {
            if (closed) throw IOException("stream closed")
            if (System.currentTimeMillis() > until) throw IOException("timed out waiting for piece $piece")
            Thread.sleep(sleep)
            sleep = minOf(sleep * 2, 150)
        }
        if (!loggedFirstData) {
            loggedFirstData = true
            L.i(TAG, "${infoHash.take(8)} first data after ${System.currentTimeMillis() - addedAt} ms")
        }
        val pieceEndInFile = (piece + 1L) * pieceLen - fileOffset
        val n = minOf(len.toLong(), pieceEndInFile - offset, fileSize - offset).toInt()
        val ch = synchronized(lock) {
            channel ?: RandomAccessFile(path, "r").channel.also { channel = it }
        }
        val r = ch.read(ByteBuffer.wrap(buf, off, n), offset)
        if (r <= 0) throw IOException("short read at $offset")
        return r
    }

    private fun readFully(offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var done = 0
        while (done < len) {
            val r = read(offset + done, out, done, len - done)
            if (r < 0) break
            done += r
        }
        return out
    }

    /**
     * The OpenSubtitles "movie hash" (file size + 64-bit sum of the first and last 64 KB).
     * It identifies this exact release, so subtitles match its timing. Uses head/tail pieces,
     * which are fetched first anyway.
     */
    fun openSubtitlesHash(): String {
        val chunk = 65536
        var hash = fileSize
        for (start in listOf(0L, maxOf(0, fileSize - chunk))) {
            val bytes = ByteBuffer.wrap(readFully(start, minOf(chunk.toLong(), fileSize).toInt())).order(ByteOrder.LITTLE_ENDIAN)
            while (bytes.remaining() >= 8) hash += bytes.long
        }
        return "%016x".format(hash)
    }

    fun startup(): Startup {
        val h = handle ?: session.find(Sha1Hash.parseHex(infoHash))?.also { handle = it }
        val st = h?.let { runCatching { it.status() }.getOrNull() }
        val peers = st?.numPeers() ?: 0
        val rate = st?.downloadPayloadRate() ?: 0
        if (h == null || !isReady) return Startup(1, 0, 0, peers, rate)
        fun bytes(ps: Iterable<Int>) = ps.sumOf { if (h.havePiece(it)) pieceLen.toLong() else 0L }
        val pinnedNeed = pinned.size.toLong() * pieceLen
        val pinnedHave = bytes(pinned)
        if (pinnedHave < pinnedNeed) return Startup(2, pinnedHave, pinnedNeed, peers, rate)
        val w = window
        if (w.isEmpty()) return Startup(3, 0, 0, peers, rate)
        val first = w.first..minOf(w.last, w.first + START_PIECES - 1)
        return Startup(3, bytes(first), first.count().toLong() * pieceLen, peers, rate)
    }

    fun close() {
        closed = true
        synchronized(lock) {
            runCatching { channel?.close() }
            channel = null
        }
    }
}
