package dev.tunein.tv.ui

import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import dev.tunein.tv.L
import dev.tunein.tv.R
import dev.tunein.tv.TuneInApp
import dev.tunein.tv.schedule.ChannelConfig
import dev.tunein.tv.schedule.Channels
import dev.tunein.tv.schedule.ScheduleEntry
import dev.tunein.tv.schedule.Scheduler
import dev.tunein.tv.torrent.TorrentStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The whole TV experience: open the app and you land on the last channel, mid-movie,
 * exactly where the schedule says we are right now.
 *
 * Remote: up / down / OK show the on-screen panel (now playing, channels, subtitles);
 * left / right move between its buttons; down or Back hides it. CH+/CH− and 1–5 change channel.
 */
class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "TuneIn"
        private const val PREFETCH_BEFORE_END_MS = 10 * 60_000L
        private const val STALL_FAILOVER_MS = 60_000L
        private const val OSD_MS = 8_000L
        private const val EXT_SUB_LABEL = "English (OpenSubtitles)"
    }

    private val app get() = application as TuneInApp
    private val channels: List<ChannelConfig> = Channels.ALL
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView

    private lateinit var tuning: View
    private lateinit var tuningChannel: TextView
    private lateinit var tuningTitle: TextView
    private lateinit var tuningStatus: TextView
    private lateinit var tuningSpinner: ProgressBar
    private lateinit var osd: View
    private lateinit var osdChannel: TextView
    private lateinit var osdTitle: TextView
    private lateinit var osdTime: TextView
    private lateinit var osdProgress: ProgressBar
    private lateinit var osdNext: TextView
    private lateinit var osdStatus: TextView
    private val channelButtons = mutableListOf<Button>()
    private lateinit var subsButton: Button

    private var channelIdx = 0
    private var entries: List<ScheduleEntry> = emptyList()
    private var entry: ScheduleEntry? = null
    private var streamIdx = 0
    private var stream: TorrentStream? = null
    private var prefetchHash: String? = null
    private var bufferingSince = 0L
    private var tuneStartedAt = 0L
    private var osdUntil = 0L
    private var offAir = false        // current slot has nothing playable; wait for the next one
    private var subsApplied = false
    private var warmedOthers = false

    private var startJob: Job? = null
    private var tuneJob: Job? = null
    private var tickJob: Job? = null
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        playerView = findViewById(R.id.player)
        tuning = findViewById(R.id.tuning)
        tuningChannel = findViewById(R.id.tuningChannel)
        tuningTitle = findViewById(R.id.tuningTitle)
        tuningStatus = findViewById(R.id.tuningStatus)
        tuningSpinner = findViewById(R.id.tuningSpinner)
        osd = findViewById(R.id.osd)
        osdChannel = findViewById(R.id.osdChannel)
        osdTitle = findViewById(R.id.osdTitle)
        osdTime = findViewById(R.id.osdTime)
        osdProgress = findViewById(R.id.osdProgress)
        osdNext = findViewById(R.id.osdNext)
        osdStatus = findViewById(R.id.osdStatus)
        buildControls(findViewById(R.id.osdControls))

        // Small buffers: ~15–40 s of video in RAM is plenty; the torrent itself lives on disk.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 40_000, 2_000, 4_000)
            .setTargetBufferBytes(40 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        // Long timeouts: the local server blocks while pieces are still downloading.
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(60_000)
            .setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage("en")
            .setPreferredTextLanguage("en")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !app.subtitlesOn)
            .build()
        player.addListener(playerListener)
        playerView.player = player
        playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setFractionalTextSize(0.055f)
            setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (osd.visibility == View.VISIBLE) hideOsd() else finish()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        channelIdx = app.lastChannel - 1
        refreshControls()
        startJob = lifecycleScope.launch {
            showCard(channelLabel(), "Starting up…", "")
            withContext(app.engineLane) { app.engine.start() }
            tune()
            warmPools()
            startTicker()
        }
    }

    override fun onStop() {
        super.onStop()
        // No background downloading: when the TV leaves the app, drop everything.
        startJob?.cancel()
        tuneJob?.cancel()
        tickJob?.cancel()
        player.stop()
        player.clearMediaItems()
        stream = null
        prefetchHash = null
        app.appScope.launch(app.engineLane) { app.engine.stop() }
    }

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }

    // ---- tuning ----------------------------------------------------------------------------

    private fun channel() = channels[channelIdx]
    private fun channelLabel(ch: ChannelConfig = channel()) = "CH ${ch.number} · ${ch.name.uppercase()}"

    private fun switchChannel(delta: Int) = setChannel((channelIdx + delta).mod(channels.size))

    private fun setChannel(idx: Int) {
        if (idx == channelIdx && entry != null && !offAir) return
        channelIdx = idx
        app.lastChannel = channel().number
        refreshControls()
        tune()
    }

    /** Work out what's on the current channel right now and start playing it at the live offset. */
    private fun tune() {
        tuneJob?.cancel()
        player.stop()
        player.clearMediaItems()
        entry = null
        stream = null
        offAir = false
        bufferingSince = 0
        tuneStartedAt = System.currentTimeMillis()
        val ch = channel()
        showCard(channelLabel(), "", "Checking the schedule…")
        tuneJob = lifecycleScope.launch {
            try {
                entries = app.repo.schedule(ch)
                val e = Scheduler.entryAt(entries, System.currentTimeMillis())
                    ?: throw IllegalStateException("Nothing scheduled right now")
                entry = e
                playEntry(e, 0)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                L.e(TAG, "tune failed", t)
                offAir = true
                showCard(channelLabel(), "No signal", "${t.message ?: t.javaClass.simpleName}\nRetrying in 30 s", spinner = false)
                delay(30_000)
                if (isActive) tune()
            }
        }
    }

    private suspend fun playEntry(e: ScheduleEntry, si: Int) {
        if (si >= e.streams.size) {
            offAir = true
            showCard(
                channelLabel(), "Technical difficulties",
                "We'll be right back with ${Scheduler.nextAfter(entries, e)?.movie?.name ?: "the next movie"} at ${timeFmt.format(Date(e.endMs))}",
                spinner = false,
            )
            return
        }
        streamIdx = si
        subsApplied = false
        needExtSubs = false
        extSubsAttached = false
        extSubUrl = null
        val opt = e.streams[si]
        val title = movieTitle(e)
        showCard(channelLabel(), title, "Finding peers…")
        L.i(TAG, "tuning ${e.movie.name} via ${opt.title} (${opt.seeders} seeders, ${opt.sizeBytes / 1_048_576} MB)")
        val s = app.engine.open(opt.infoHash, opt.fileIdx)
        stream = s
        app.engine.keepOnly(setOfNotNull(opt.infoHash, prefetchHash))

        // Start fetching around the live position right away (fraction of the film's runtime).
        val offset = (System.currentTimeMillis() - e.startMs).coerceAtLeast(0)
        val runtimeMs = (if (e.movie.runtimeMin > 0) e.movie.runtimeMin else Scheduler.DEFAULT_RUNTIME_MIN) * 60_000.0
        s.hintPosition(offset / runtimeMs)

        val ok = withContext(Dispatchers.IO) { s.awaitReady(45_000) }
        if (!ok) {
            L.w(TAG, "no metadata for ${opt.infoHash} after 45 s, trying next torrent")
            playEntry(e, si + 1)
            return
        }
        val url = withContext(Dispatchers.IO) { app.server.url(s) }
        val liveOffset = (System.currentTimeMillis() - e.startMs).coerceAtLeast(0)
        showCard(channelLabel(), title, "Joining at ${formatDuration(liveOffset)}…")
        // Play straight away; subtitles are looked up in parallel and only attached if the file
        // turns out to have no English track of its own.
        val item = MediaItem.fromUri(url)
        currentItem = item
        player.setMediaItem(item, liveOffset)
        player.prepare()
        player.playWhenReady = true
        subsJob?.cancel()
        subsJob = lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val hash = runCatching { s.openSubtitlesHash() }.getOrNull()
                app.subtitles.english(e.movie.imdbId, s.fileName, s.fileSize, hash)
            }
            if (stream === s) {
                extSubUrl = found
                maybeAttachExternalSubs()
            }
        }
    }

    private var currentItem: MediaItem? = null
    private var subsJob: Job? = null
    private var extSubUrl: String? = null
    private var needExtSubs = false
    private var extSubsAttached = false

    private fun failover(reason: String) {
        val e = entry ?: return
        L.w(TAG, "failover: $reason")
        player.stop()
        tuneJob?.cancel()
        tuneJob = lifecycleScope.launch { playEntry(e, streamIdx + 1) }
    }

    /** Prefer the torrent's own English subtitles; otherwise attach the OpenSubtitles file. */
    private fun chooseSubtitles(tracks: Tracks) {
        if (subsApplied || tracks.groups.isEmpty()) return
        subsApplied = true
        fun isEnglish(f: androidx.media3.common.Format) = f.language?.startsWith("en") == true
        tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { g ->
            g.getTrackFormat(0).let { L.i(TAG, "audio: ${it.sampleMimeType} ${it.channelCount}ch ${it.language} selected=${g.isSelected}") }
        }
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val embedded = text.firstOrNull { g -> (0 until g.length).any { isEnglish(g.getTrackFormat(it)) } }
        L.i(TAG, "text tracks: ${text.joinToString { g -> g.getTrackFormat(0).let { "${it.language}/${it.label}" } }} -> ${if (embedded != null) "embedded" else "external"}")
        if (embedded != null) {
            val idx = (0 until embedded.length).first { isEnglish(embedded.getTrackFormat(it)) }
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(embedded.mediaTrackGroup, idx))
                .build()
        } else {
            needExtSubs = true
            maybeAttachExternalSubs()
        }
    }

    /** Re-sets the media item with the subtitle file at the current position (data is already on disk). */
    private fun maybeAttachExternalSubs() {
        val url = extSubUrl ?: return
        val item = currentItem ?: return
        if (!needExtSubs || extSubsAttached) return
        extSubsAttached = true
        val sub = MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("en")
            .setLabel(EXT_SUB_LABEL)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val withSubs = item.buildUpon().setSubtitleConfigurations(listOf(sub)).build()
        currentItem = withSubs
        L.i(TAG, "attaching external English subtitles")
        player.setMediaItem(withSubs, player.currentPosition)
        player.prepare()
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_READY -> {
                    if (tuning.visibility == View.VISIBLE) {
                        L.i(TAG, "playing ${System.currentTimeMillis() - tuneStartedAt} ms after tune")
                    }
                    bufferingSince = 0
                    tuning.visibility = View.GONE
                    if (!warmedOthers) warmOtherChannels()
                }
                Player.STATE_BUFFERING -> if (bufferingSince == 0L) bufferingSince = System.currentTimeMillis()
                Player.STATE_ENDED -> {
                    // The film ran shorter than its slot (or we joined after it finished).
                    val next = entry?.let { Scheduler.nextAfter(entries, it) }
                    showCard(
                        channelLabel(), "Up next",
                        next?.let { "${movieTitle(it)} at ${timeFmt.format(Date(it.startMs))}" } ?: "",
                        spinner = false,
                    )
                }
                else -> Unit
            }
        }

        override fun onTracksChanged(tracks: Tracks) = chooseSubtitles(tracks)

        override fun onPlayerError(error: PlaybackException) {
            L.e(TAG, "player error ${error.errorCodeName}", error)
            failover(error.errorCodeName)
        }
    }

    /** Fetch every channel's movie list in the background (only slow the first time ever). */
    private fun warmPools() {
        app.appScope.launch(Dispatchers.IO) {
            channels.filter { it != channel() }.forEach { runCatching { app.repo.warmPool(it) } }
        }
    }

    /** Plan the other channels in the background so switching to them is quick. */
    private fun warmOtherChannels() {
        warmedOthers = true
        app.appScope.launch {
            delay(15_000)
            for (ch in channels) runCatching { app.repo.schedule(ch) }
        }
    }

    // ---- ticker: slot changes, prefetch, stall detection, overlays --------------------------

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            while (isActive) {
                tick()
                delay(1_000)
            }
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val e = entry

        if (e != null && now >= e.endMs) {
            tune() // next slot begins
            return
        }

        if (e != null && now >= e.endMs - PREFETCH_BEFORE_END_MS) prefetchNext(e)

        if (bufferingSince > 0 && player.playbackState == Player.STATE_BUFFERING) {
            val stalled = now - bufferingSince
            if (stalled > 2_000 && tuning.visibility != View.VISIBLE) {
                showCard(channelLabel(), entry?.let { movieTitle(it) } ?: "", "")
            }
            if (stalled > STALL_FAILOVER_MS) {
                bufferingSince = 0
                failover("stalled for ${stalled / 1000}s")
            }
        }

        val s = stream
        if (tuning.visibility == View.VISIBLE && !offAir && player.playbackState != Player.STATE_ENDED && s?.isReady == true) {
            val st = s.stats()
            if ((now - tuneStartedAt) / 1000 % 5 == 0L) L.i(TAG, "tuning +${(now - tuneStartedAt) / 1000}s: ${st.peers} peers, ${st.downloadRate / 1024} KB/s, ${st.downloadedBytes / 1_048_576} MB downloaded")
            tuningStatus.text = "${st.peers} peers · ${speed(st.downloadRate)} · ${st.downloadedBytes / 1_048_576} MB downloaded"
        }

        if (osd.visibility == View.VISIBLE) {
            if (now > osdUntil) hideOsd() else updateOsd()
        }
    }

    private fun prefetchNext(current: ScheduleEntry) {
        val next = Scheduler.nextAfter(entries, current)
        if (next == null) return
        val opt = next.streams.firstOrNull() ?: return
        if (prefetchHash == opt.infoHash) return
        prefetchHash = opt.infoHash
        L.i(TAG, "prefetching ${next.movie.name}")
        val s = app.engine.open(opt.infoHash, opt.fileIdx)
        lifecycleScope.launch(Dispatchers.IO) { s.awaitReady(120_000) } // fetches head + tail pieces
    }

    // ---- overlays --------------------------------------------------------------------------

    private fun showCard(channel: String, title: String, status: String, spinner: Boolean = true) {
        tuningChannel.text = channel
        tuningTitle.text = title
        tuningStatus.text = status
        tuningSpinner.visibility = if (spinner) View.VISIBLE else View.INVISIBLE
        tuning.visibility = View.VISIBLE
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun controlButton(text: String) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setBackgroundResource(R.drawable.button_bg)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(16), dp(8), dp(16), dp(8))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = dp(10) }
    }

    private fun buildControls(row: LinearLayout) {
        channels.forEachIndexed { i, ch ->
            val b = controlButton("${ch.number}  ${ch.shortName}")
            b.setOnClickListener { setChannel(i) }
            channelButtons += b
            row.addView(b)
        }
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) // pushes subtitles to the right
        subsButton = controlButton("")
        subsButton.setOnClickListener {
            app.subtitlesOn = !app.subtitlesOn
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !app.subtitlesOn)
                .build()
            refreshControls()
        }
        (subsButton.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        row.addView(subsButton)
    }

    /** Focused: dark text on the orange highlight. Current channel (unfocused): orange text. */
    private val buttonText by lazy {
        android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(0xFF111111.toInt(), getColor(R.color.accent), Color.WHITE),
        )
    }

    private fun refreshControls() {
        channelButtons.forEachIndexed { i, b ->
            val current = i == channelIdx
            b.isSelected = current
            b.setTextColor(buttonText)
            b.setTypeface(null, if (current) Typeface.BOLD else Typeface.NORMAL)
        }
        if (::subsButton.isInitialized) subsButton.setTextColor(buttonText)
        if (::subsButton.isInitialized) subsButton.text = if (app.subtitlesOn) "Subtitles: On" else "Subtitles: Off"
    }

    private fun showOsd() {
        osdUntil = System.currentTimeMillis() + OSD_MS
        refreshControls()
        updateOsd()
        osd.visibility = View.VISIBLE
        channelButtons[channelIdx].requestFocus()
    }

    private fun hideOsd() {
        osd.visibility = View.GONE
    }

    private fun updateOsd() {
        val e = entry
        osdChannel.text = channelLabel()
        val s = stream
        osdStatus.text = if (s?.isReady == true) {
            val st = s.stats()
            "${st.peers} peers · ${speed(st.downloadRate)}" +
                (e?.streams?.getOrNull(streamIdx)?.let { " · ${it.sizeBytes / 1_048_576} MB file" } ?: "")
        } else ""
        if (e == null) {
            osdTitle.text = "Tuning…"
            osdTime.text = ""
            osdNext.text = ""
            osdProgress.progress = 0
            return
        }
        val now = System.currentTimeMillis()
        osdTitle.text = movieTitle(e)
        osdTime.text = "${timeFmt.format(Date(e.startMs))} – ${timeFmt.format(Date(e.endMs))}" +
            (e.movie.rating?.let { "   ★ $it" } ?: "") +
            "   ${formatDuration(e.endMs - now)} left"
        osdProgress.progress = (((now - e.startMs).toDouble() / (e.endMs - e.startMs)) * 1000).toInt()
        osdNext.text = Scheduler.nextAfter(entries, e)?.let { "Next: ${movieTitle(it)} at ${timeFmt.format(Date(it.startMs))}" } ?: ""
    }

    private fun speed(bytesPerSec: Int) =
        if (bytesPerSec >= 1_048_576) "%.1f MB/s".format(bytesPerSec / 1_048_576.0) else "${bytesPerSec / 1024} KB/s"

    private fun movieTitle(e: ScheduleEntry) = e.movie.name + (e.movie.year?.let { " ($it)" } ?: "")

    private fun formatDuration(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
    }

    // ---- remote control --------------------------------------------------------------------

    private val osdKeys = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE,
    )

    private var swallowUp = -1

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && code == swallowUp) {
            swallowUp = -1
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { if (down) switchChannel(+1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (down) switchChannel(-1); return true }
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> {
                val idx = code - KeyEvent.KEYCODE_1
                if (down && idx < channels.size) setChannel(idx)
                return true
            }
        }
        if (code !in osdKeys) return super.dispatchKeyEvent(event)
        if (osd.visibility != View.VISIBLE) {
            if (down) {
                showOsd()
                swallowUp = code // the matching key-up must not press the newly focused button
            }
            return true
        }
        osdUntil = System.currentTimeMillis() + OSD_MS
        return when (code) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) hideOsd(); true }
            KeyEvent.KEYCODE_DPAD_UP -> true
            else -> super.dispatchKeyEvent(event) // left/right move focus, OK presses the button
        }
    }
}
