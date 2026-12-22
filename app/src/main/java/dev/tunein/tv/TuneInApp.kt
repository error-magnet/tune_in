package dev.tunein.tv

import android.app.Application
import android.content.Context
import dev.tunein.tv.data.CinemetaClient
import dev.tunein.tv.data.MetaClient
import dev.tunein.tv.data.ScheduleRepository
import dev.tunein.tv.data.SubtitlesClient
import dev.tunein.tv.data.TmdbClient
import dev.tunein.tv.data.TorrentioClient
import dev.tunein.tv.schedule.Channels
import dev.tunein.tv.schedule.StreamPicker
import dev.tunein.tv.torrent.StreamServer
import dev.tunein.tv.torrent.TorrentEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** Holds the app-wide singletons. */
class TuneInApp : Application() {
    lateinit var repo: ScheduleRepository; private set
    lateinit var engine: TorrentEngine; private set
    lateinit var server: StreamServer; private set
    lateinit var meta: MetaClient; private set
    val subtitles = SubtitlesClient()

    /** Engine start/stop run here, one at a time and in order (stop from onStop, start from onStart). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val engineLane = Dispatchers.IO.limitedParallelism(1)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val prefs by lazy { getSharedPreferences("tunein", Context.MODE_PRIVATE) }

    var lastChannel: Int
        get() = prefs.getInt("last_channel", 1).coerceIn(1, Channels.ALL.size)
        set(v) = prefs.edit().putInt("last_channel", v).apply()

    var subtitlesOn: Boolean
        get() = prefs.getBoolean("subtitles", true)
        set(v) = prefs.edit().putBoolean("subtitles", v).apply()

    override fun onCreate() {
        super.onCreate()
        L.init(getExternalFilesDir(null) ?: filesDir, legacyDir = filesDir)
        L.i("TuneIn", "---- app start ----")
        engine = TorrentEngine(File(cacheDir, "torrents"), File(filesDir, "session.state"))
        server = StreamServer(engine)
        meta = MetaClient(File(filesDir, "meta"))
        repo = ScheduleRepository(
            dir = File(filesDir, "schedules"),
            cinemeta = CinemetaClient(File(cacheDir, "catalog"), TmdbClient(BuildConfig.TMDB_TOKEN, File(filesDir, "tmdb"))) { name -> assets.open(name).bufferedReader().use { it.readText() } },
            torrentio = TorrentioClient(),
            // The whole movie may end up on disk: keep ~700 MB of the TV's storage free.
            maxStreamSize = { minOf(StreamPicker.DEFAULT_MAX_SIZE, engine.freeBytes() - 700L * 1024 * 1024) },
        )
    }
}
