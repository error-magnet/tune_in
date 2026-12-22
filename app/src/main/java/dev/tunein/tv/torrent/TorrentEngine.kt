package dev.tunein.tv.torrent

import dev.tunein.tv.L
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.swig.session_handle
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One libtorrent session for the whole app, tuned like Stremio's streaming server:
 * a modest connection cap, pieces written to disk (never held in RAM), and only the
 * pieces the player is about to need are requested.
 *
 * At most two torrents are kept: the one on screen and the next movie being prefetched.
 * Everything is removed (files included) when the app goes to the background.
 */
class TorrentEngine(private val root: File, private val stateFile: File) {
    companion object {
        private const val TAG = "TorrentEngine"

        // Public trackers; DHT finds peers too, but trackers make the first peers arrive much faster.
        private val TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.openbittorrent.com:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://opentracker.i2p.rocks:6969/announce",
            "http://tracker.openbittorrent.com:80/announce",
            "udp://open.tracker.cl:1337/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker-udp.gbitt.info:80/announce",
            "udp://tracker.theoks.net:6969/announce",
            "udp://tracker.qu.ax:6969/announce",
            "https://tracker.tamersunion.org:443/announce",
        )
    }

    // Lazy: this loads the native library, which would otherwise hold up the app's first frame.
    private val session by lazy { SessionManager(false) }
    private val cleaned = CountDownLatch(1) // leftovers from a previous run are gone
    private val streams = ConcurrentHashMap<String, TorrentStream>()
    @Volatile private var running = false
    private var saver: java.util.Timer? = null

    private fun saveState() {
        if (!running) return
        runCatching { session.saveState()?.let { stateFile.writeBytes(it) } }
            .onFailure { L.w(TAG, "could not save session state", it) }
    }

    @Synchronized
    fun start() {
        if (running) return
        root.deleteRecursively() // leftovers from a previous run are never reused
        root.mkdirs()
        cleaned.countDown()
        val sp = SettingsPack()
            .connectionsLimit(100)           // ~55 per torrent like Stremio, room for the prefetch
            .activeDownloads(4)
            .activeSeeds(2)
            .activeLimit(6)
            .maxPeerlistSize(1000)
            .maxQueuedDiskBytes(4 * 1024 * 1024)
            .uploadRateLimit(1024 * 1024)    // share back, but don't saturate the uplink
            .alertQueueSize(500)
        // Streaming wants peers *now*: connect fast, give up on slow peers quickly, ask every tracker.
        fun int(k: settings_pack.int_types, v: Int) = sp.setInteger(k.swigValue(), v)
        fun bool(k: settings_pack.bool_types, v: Boolean) = sp.setBoolean(k.swigValue(), v)
        int(settings_pack.int_types.connection_speed, 100)       // connection attempts per second (default 30)
        int(settings_pack.int_types.torrent_connect_boost, 80)   // burst of connections when a torrent starts
        int(settings_pack.int_types.peer_connect_timeout, 7)
        int(settings_pack.int_types.handshake_timeout, 7)
        int(settings_pack.int_types.request_timeout, 8)          // default 60 s; Stremio uses ~4 s
        int(settings_pack.int_types.piece_timeout, 6)
        int(settings_pack.int_types.min_reconnect_time, 20)
        int(settings_pack.int_types.stop_tracker_timeout, 1)     // default 5 s: re-opening the app waits for this
        bool(settings_pack.bool_types.announce_to_all_trackers, true)
        bool(settings_pack.bool_types.announce_to_all_tiers, true)
        bool(settings_pack.bool_types.strict_end_game_mode, false) // let slow blocks be re-requested elsewhere
        bool(settings_pack.bool_types.smooth_connects, false)
        bool(settings_pack.bool_types.prioritize_partial_pieces, true)
        // Restore the DHT routing table from last time: a cold DHT takes 10–30 s to find peers.
        val params = runCatching { if (stateFile.exists()) SessionParams(stateFile.readBytes()) else null }.getOrNull()
        if (params != null) params.settings = sp
        session.start(params ?: SessionParams(sp))
        running = true
        L.i(TAG, "session started")
        // Also save the DHT state periodically: a force-stopped app never reaches stop().
        saver?.cancel()
        saver = java.util.Timer("dht-save", true).apply {
            schedule(object : java.util.TimerTask() { override fun run() = saveState() }, 120_000L, 300_000L)
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        streams.keys.toList().forEach { remove(it) }
        saver?.cancel()
        saveState()
        session.stop()
        running = false
        root.deleteRecursively()
        L.i(TAG, "session stopped")
    }

    /** Adds the torrent if needed. Metadata arrives asynchronously; see [TorrentStream.awaitReady]. */
    fun open(infoHash: String, fileIdx: Int): TorrentStream {
        val hash = infoHash.lowercase()
        streams[hash]?.let { return it }
        synchronized(this) {
            streams[hash]?.let { return it }
            check(running) { "engine not running" }
            val magnet = buildString {
                append("magnet:?xt=urn:btih:").append(hash)
                TRACKERS.forEach { append("&tr=").append(java.net.URLEncoder.encode(it, "UTF-8")) }
            }
            // DEFAULT_DONT_DOWNLOAD: nothing is fetched until we prioritise pieces ourselves.
            session.download(magnet, root, TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            val s = TorrentStream(hash, fileIdx, session, root)
            streams[hash] = s
            L.i(TAG, "added $hash#$fileIdx")
            return s
        }
    }

    fun get(infoHash: String): TorrentStream? = streams[infoHash.lowercase()]

    /** Drop every torrent not in [keep], deleting its data. */
    fun keepOnly(keep: Set<String>) {
        val k = keep.map { it.lowercase() }.toSet()
        streams.keys.filter { it !in k }.forEach { remove(it) }
    }

    private fun remove(hash: String) {
        val s = streams.remove(hash) ?: return
        s.close()
        s.handle?.let { h ->
            runCatching { session.remove(h, session_handle.delete_files) }
                .onFailure { L.w(TAG, "remove failed", it) }
        }
        L.i(TAG, "removed $hash")
    }

    /** Free space once old downloads are gone, so it waits for a start/stop in progress. Blocking. */
    fun freeBytes(): Long {
        cleaned.await(10, TimeUnit.SECONDS)
        return synchronized(this) { root.apply { mkdirs() }.usableSpace }
    }

    fun downloadRate(): Long = if (running) session.downloadRate() else 0
}
