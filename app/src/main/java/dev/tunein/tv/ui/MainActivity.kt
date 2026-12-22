package dev.tunein.tv.ui

import android.graphics.Color
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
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
import dev.tunein.tv.data.ScheduleRepository
import dev.tunein.tv.schedule.ChannelConfig
import dev.tunein.tv.schedule.Channels
import dev.tunein.tv.schedule.ScheduleEntry
import dev.tunein.tv.schedule.Scheduler
import dev.tunein.tv.torrent.TorrentStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
 * Remote: up / down / OK show the on-screen panel (now playing + Channels / Schedule / Subtitles);
 * left / right move between its buttons; down or Back hides it. Channels and Schedule open a
 * side sheet (up / down to browse, Back to return). CH+/CH− and 1–5 change channel.
 */
class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "TuneIn"
        private const val PREFETCH_BEFORE_END_MS = 10 * 60_000L
        private const val STALL_FAILOVER_MS = 60_000L
        private const val MAX_BUFFERING_MS = 240_000L // give up on a torrent even if it is trickling in
        private const val MIN_ALIVE_RATE = 100 * 1024 // bytes/s
        private const val OSD_MS = 10_000L
        private const val SLOW_UI_MS = 100L
        private const val LOUDNESS_GAIN_MB = 600 // +6 dB: stereo downmixes of 5.1 tracks come out quiet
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
    private lateinit var tuningDetail: TextView
    private lateinit var osd: View
    private lateinit var osdChannel: TextView
    private lateinit var osdTitle: TextView
    private lateinit var osdTime: TextView
    private lateinit var osdProgress: ProgressBar
    private lateinit var osdNext: TextView
    private lateinit var osdDesc: TextView
    private lateinit var osdCrew: TextView
    private lateinit var channelsButton: Button
    private lateinit var scheduleButton: Button
    private lateinit var subsButton: Button
    private lateinit var sheet: View
    private lateinit var sheetTitle: TextView
    private lateinit var sheetHint: TextView
    private lateinit var sheetScroll: ScrollView
    private lateinit var sheetList: LinearLayout
    private lateinit var sheetCols: LinearLayout
    private lateinit var sheetClock: TextView
    private lateinit var sheetDetail: View
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailCrew: TextView
    private var sheetMode = Sheet.NONE
    private var okArmed = false // OK must be pressed *inside* the guide before a row acts
    private var sheetJob: Job? = null
    private var loudness: LoudnessEnhancer? = null
    private var smoothRate = 0.0
    private var hasPlayed = false

    private enum class Sheet { NONE, CHANNELS, SCHEDULE }

    private var channelIdx = 0
    private var entries: List<ScheduleEntry> = emptyList()
    private var entry: ScheduleEntry? = null
    private var streamIdx = 0
    private var stream: TorrentStream? = null
    private var prefetchHash: String? = null
    private var bufferingSince = 0L
    private var lastDataAt = 0L       // last time the torrent was downloading at a useful speed
    private var tuneStartedAt = 0L
    private var osdUntil = 0L
    private var offAir = false        // current slot has nothing playable; wait for the next one
    private var subsApplied = false
    private var warmedOthers = false

    private var statusJob: Job? = null
    private var warmJob: Job? = null
    @Volatile private var startup: TorrentStream.Startup? = null
    private var tuneJob: Job? = null
    private var tickJob: Job? = null
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val qualityRe = Regex("""(2160p|1080p|720p)""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        playerView = findViewById(R.id.player)
        tuning = findViewById(R.id.tuning)
        tuningChannel = findViewById(R.id.tuningChannel)
        tuningTitle = findViewById(R.id.tuningTitle)
        tuningStatus = findViewById(R.id.tuningStatus)
        tuningSpinner = findViewById(R.id.tuningSpinner)
        tuningDetail = findViewById(R.id.tuningDetail)
        osd = findViewById(R.id.osd)
        osdChannel = findViewById(R.id.osdChannel)
        osdTitle = findViewById(R.id.osdTitle)
        osdTime = findViewById(R.id.osdTime)
        osdProgress = findViewById(R.id.osdProgress)
        osdNext = findViewById(R.id.osdNext)
        osdDesc = findViewById(R.id.osdDesc)
        osdCrew = findViewById(R.id.osdCrew)
        sheet = findViewById(R.id.sheet)
        sheetTitle = findViewById(R.id.sheetTitle)
        sheetHint = findViewById(R.id.sheetHint)
        sheetScroll = findViewById(R.id.sheetScroll)
        sheetList = findViewById(R.id.sheetList)
        sheetCols = findViewById(R.id.sheetCols)
        sheetClock = findViewById(R.id.sheetClock)
        sheetDetail = findViewById(R.id.sheetDetail)
        detailTitle = findViewById(R.id.detailTitle)
        detailMeta = findViewById(R.id.detailMeta)
        detailDesc = findViewById(R.id.detailDesc)
        detailCrew = findViewById(R.id.detailCrew)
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
        // Our own audio session so we can attach a loudness boost (it has a built-in limiter).
        val sessionId = (getSystemService(AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
        player.audioSessionId = sessionId
        loudness = runCatching {
            LoudnessEnhancer(sessionId).apply { setTargetGain(LOUDNESS_GAIN_MB); enabled = true }
        }.onFailure { L.w(TAG, "no loudness enhancer", it) }.getOrNull()
        playerView.player = player
        playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setFractionalTextSize(0.055f)
            setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        }
    }

    override fun onStart() {
        super.onStart()
        channelIdx = app.lastChannel - 1
        refreshControls()
        // The lane runs in order, so the first engine.open() simply queues up behind this. The
        // line-up and the menus don't need the engine and are usable straight away.
        app.appScope.launch(app.engineLane) { app.engine.start() }
        tune()
        startTicker()
    }

    override fun onStop() {
        super.onStop()
        // No background downloading: when the TV leaves the app, drop everything.
        tuneJob?.cancel()
        subsJob?.cancel()
        statusJob?.cancel()
        warmJob?.cancel()
        warmedOthers = false
        tickJob?.cancel()
        sheetJob?.cancel()
        player.stop()
        player.clearMediaItems()
        stream = null
        prefetchHash = null
        app.appScope.launch(app.engineLane) { app.engine.stop() }
    }

    override fun onDestroy() {
        loudness?.release()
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
        startup = null
        offAir = false
        bufferingSince = 0
        hasPlayed = false
        smoothRate = 0.0
        tuneStartedAt = System.currentTimeMillis()
        val ch = channel()
        showCard(channelLabel(), "", "Tuning in…")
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
        showCard(channelLabel(), title, "Tuning in…")
        tuningSpinner.progress = 0
        loadInfo(e)
        L.i(TAG, "tuning ${e.movie.name} via ${opt.title} (${opt.seeders} seeders, ${opt.sizeBytes / 1_048_576} MB)")
        val keep = setOfNotNull(opt.infoHash, prefetchHash)
        val runtimeMs = (if (e.movie.runtimeMin > 0) e.movie.runtimeMin else Scheduler.DEFAULT_RUNTIME_MIN) * 60_000.0
        // Engine calls wait for libtorrent's own thread (seconds, on a busy TV): never on the UI thread.
        val s = withContext(app.engineLane) {
            app.engine.open(opt.infoHash, opt.fileIdx).also {
                app.engine.keepOnly(keep)
                // Start fetching around the live position right away (fraction of the film's runtime).
                it.hintPosition((System.currentTimeMillis() - e.startMs).coerceAtLeast(0) / runtimeMs)
            }
        }
        stream = s
        watchStatus(s)

        val ok = withContext(Dispatchers.IO) { s.awaitReady(45_000) }
        if (!ok) {
            L.w(TAG, "no metadata for ${opt.infoHash} after 45 s, trying next torrent")
            playEntry(e, si + 1)
            return
        }
        val url = withContext(Dispatchers.IO) { app.server.url(s) }
        val liveOffset = (System.currentTimeMillis() - e.startMs).coerceAtLeast(0)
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

    /** Polls the torrent's progress off the UI thread, only while the tuning card needs it. */
    private fun watchStatus(s: TorrentStream) {
        statusJob?.cancel()
        startup = null
        statusJob = lifecycleScope.launch {
            while (isActive && stream === s) {
                if (tuning.visibility == View.VISIBLE) startup = withContext(Dispatchers.IO) { s.startup() }
                delay(1_000)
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
                    hasPlayed = true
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

    /** Plan the other channels in the background so switching to them is quick. */
    private fun warmOtherChannels() {
        warmedOthers = true
        warmJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(15_000)
            for (ch in channels) {
                if (!isActive) return@launch
                runCatching { app.repo.schedule(ch) }
            }
        }
    }

    // ---- ticker: slot changes, prefetch, stall detection, overlays --------------------------

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            while (isActive) {
                timed("tick") { tick() }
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
            // Slow but still downloading is not a stall: switching torrents would start from zero.
            if ((startup?.rate ?: 0) >= MIN_ALIVE_RATE) lastDataAt = now
            val silent = now - maxOf(lastDataAt, bufferingSince)
            if (silent > STALL_FAILOVER_MS || stalled > MAX_BUFFERING_MS) {
                bufferingSince = 0
                failover("buffering for ${stalled / 1000}s, no useful data for ${silent / 1000}s")
            }
        }

        val s = stream
        if (tuning.visibility == View.VISIBLE && !offAir && player.playbackState != Player.STATE_ENDED && s != null) {
            startup?.let { showProgress(it, now) }
        }

        if (osd.visibility == View.VISIBLE) {
            if (now > osdUntil) hideOsd() else updateOsd()
        }
        if (sheetMode != Sheet.NONE) sheetClock.text = timeFmt.format(Date(now))
    }

    private fun prefetchNext(current: ScheduleEntry) {
        val next = Scheduler.nextAfter(entries, current)
        if (next == null) return
        val opt = next.streams.firstOrNull() ?: return
        if (prefetchHash == opt.infoHash) return
        prefetchHash = opt.infoHash
        L.i(TAG, "prefetching ${next.movie.name}")
        lifecycleScope.launch {
            val s = withContext(app.engineLane) { app.engine.open(opt.infoHash, opt.fileIdx) }
            withContext(Dispatchers.IO) { s.awaitReady(120_000) } // fetches head + tail pieces
        }
    }

    // ---- overlays --------------------------------------------------------------------------

    private fun showCard(channel: String, title: String, status: String, spinner: Boolean = true) {
        tuningChannel.text = channel
        tuningTitle.text = title
        tuningStatus.text = status
        tuningDetail.text = ""
        tuningSpinner.isIndeterminate = true
        tuningSpinner.visibility = if (spinner) View.VISIBLE else View.GONE
        tuning.visibility = View.VISIBLE
    }

    /**
     * One bar for the whole start-up, driven by the torrent's real piece state. Behind it:
     * find sources (0–15 %), read the file's header and index (15–70 %), then fetch the first
     * pieces at the live position (70–100 %). The viewer just sees "Tuning in" and a time estimate.
     */
    private fun showProgress(su: TorrentStream.Startup, now: Long) {
        smoothRate = if (smoothRate == 0.0) su.rate.toDouble() else smoothRate * 0.7 + su.rate * 0.3
        val secs = (now - tuneStartedAt) / 1000
        if (secs % 5 == 0L) L.i(TAG, "tuning +${secs}s: stage ${su.stage} ${su.haveBytes / 1_048_576}/${su.needBytes / 1_048_576} MB, ${su.peers} peers, ${su.rate / 1024} KB/s")
        tuningSpinner.visibility = View.VISIBLE
        if (hasPlayed) { // stalled mid-movie
            tuningStatus.text = "Buffering…"
            tuningSpinner.isIndeterminate = true
            tuningDetail.text = ""
            return
        }
        tuningStatus.text = "Tuning in…"
        val part = if (su.needBytes > 0) su.haveBytes.toFloat() / su.needBytes else 0f
        val overall = when (su.stage) {
            1 -> 0.05f + if (su.peers > 0) 0.08f else 0f
            2 -> 0.15f + 0.55f * part
            else -> 0.70f + 0.30f * part
        }
        tuningSpinner.isIndeterminate = false
        tuningSpinner.progress = maxOf(tuningSpinner.progress, (overall * 1000).toInt()) // never goes backwards
        val remaining = (su.needBytes - su.haveBytes).coerceAtLeast(0) + if (su.stage < 3) 3L * 1_048_576 else 0L
        tuningDetail.text = when {
            su.stage == 1 -> "Connecting…"
            smoothRate < 30_000 -> "Slow connection, hang on…"
            else -> eta(remaining / smoothRate)
        }
    }

    private fun eta(seconds: Double): String = when {
        seconds < 5 -> "Almost there"
        seconds < 60 -> "About ${((seconds / 5).toInt() + 1) * 5} s"
        else -> "About ${(seconds / 60).toInt() + 1} min"
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun controlButton(text: String) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(buttonText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setBackgroundResource(R.drawable.button_bg)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(16), dp(7), dp(16), dp(7))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = dp(10) }
    }

    private fun buildControls(row: LinearLayout) {
        channelsButton = controlButton("Channels").also { b -> b.setOnClickListener { openSheet(Sheet.CHANNELS) } }
        scheduleButton = controlButton("Schedule").also { b -> b.setOnClickListener { openSheet(Sheet.SCHEDULE) } }
        subsButton = controlButton("")
        subsButton.setOnClickListener {
            app.subtitlesOn = !app.subtitlesOn
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !app.subtitlesOn)
                .build()
            refreshControls()
        }
        row.addView(channelsButton)
        row.addView(scheduleButton)
        row.addView(subsButton)
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        osdStatus = TextView(this).apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        row.addView(osdStatus)
    }

    private lateinit var osdStatus: TextView

    /** Focused: dark text on the orange highlight. */
    private val buttonText by lazy {
        android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(0xFF111111.toInt(), Color.WHITE),
        )
    }

    private fun refreshControls() {
        if (::subsButton.isInitialized) subsButton.text = if (app.subtitlesOn) "Subtitles: On" else "Subtitles: Off"
    }

    private fun showOsd(focus: View? = null) {
        osdUntil = System.currentTimeMillis() + OSD_MS
        refreshControls()
        updateOsd()
        osd.visibility = View.VISIBLE
        (focus ?: channelsButton).requestFocus()
    }

    private fun hideOsd() {
        osd.visibility = View.GONE
    }

    private fun updateOsd() {
        val e = entry
        osdChannel.text = channelLabel()
        val s = stream
        osdStatus.text = if (s?.isReady == true) {
            val opt = e?.streams?.getOrNull(streamIdx)
            val q = opt?.title?.let { qualityRe.find(it)?.value } ?: ""
            q
        } else ""
        if (e == null) {
            osdTitle.text = "Tuning…"
            osdTime.text = ""
            osdNext.text = ""
            osdDesc.text = ""
            osdCrew.text = ""
            osdProgress.progress = 0
            return
        }
        val now = System.currentTimeMillis()
        osdTitle.text = movieTitle(e)
        osdTime.text = "${timeFmt.format(Date(e.startMs))} – ${timeFmt.format(Date(e.endMs))}" +
            (e.movie.rating?.let { "   ★ $it" } ?: "") +
            "   ${formatDuration(e.endMs - now)} left"
        osdProgress.progress = (((now - e.startMs).toDouble() / (e.endMs - e.startMs)) * 1000).toInt()
        val info = app.meta.cached(e.movie.imdbId)
        osdDesc.text = info?.description ?: ""
        osdCrew.text = info?.crew() ?: ""
        osdNext.text = Scheduler.nextAfter(entries, e)?.let { "Next  ${timeFmt.format(Date(it.startMs))}  ${movieTitle(it)}" } ?: ""
    }

    /** Fetch description and crew for [e] (and the next film) in the background. */
    private fun loadInfo(e: ScheduleEntry) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                app.meta.get(e.movie.imdbId)
                Scheduler.nextAfter(entries, e)?.let { app.meta.get(it.movie.imdbId) }
            }
            if (osd.visibility == View.VISIBLE) updateOsd()
        }
    }

    // ---- Channels / Schedule guide ----------------------------------------------------------
    //
    // A TV-guide style table: one row per channel (or slot), the focused row inverts to white,
    // and a single detail strip at the bottom describes whatever row has focus.

    private fun openSheet(mode: Sheet) {
        hideOsd()
        sheetMode = mode
        okArmed = false
        tuning.alpha = 0f
        sheet.visibility = View.VISIBLE
        sheetScroll.scrollTo(0, 0)
        timed("open guide") { renderSheet(focusIdx = if (mode == Sheet.CHANNELS) channelIdx else 0) }
        sheetJob?.cancel()
        sheetJob = lifecycleScope.launch {
            if (mode == Sheet.CHANNELS) loadChannels() else loadSchedule()
        }
    }

    private fun closeSheet(backToOsd: Boolean) {
        val mode = sheetMode
        sheetJob?.cancel()
        sheetMode = Sheet.NONE
        sheet.visibility = View.GONE
        tuning.alpha = 1f
        sheetList.removeAllViews()
        if (backToOsd) showOsd(if (mode == Sheet.SCHEDULE) scheduleButton else channelsButton)
    }

    /** Re-draw the table, keeping focus on the same row. */
    private fun renderSheet(focusIdx: Int? = null) {
        val keep = focusIdx ?: (0 until sheetList.childCount).firstOrNull { sheetList.getChildAt(it).hasFocus() } ?: 0
        sheetList.removeAllViews()
        sheetCols.removeAllViews()
        when (sheetMode) {
            Sheet.CHANNELS -> renderChannels()
            Sheet.SCHEDULE -> renderSchedule()
            Sheet.NONE -> return
        }
        sheetClock.text = timeFmt.format(Date())
        val row = sheetList.getChildAt(keep.coerceIn(0, maxOf(0, sheetList.childCount - 1)))
        row?.requestFocus()
        (row?.tag as? ScheduleEntry).let { showDetail(it) }
    }

    private fun renderChannels() {
        sheetTitle.text = "CHANNELS"
        sheetHint.text = "OK  watch      BACK  close"
        sheetCols.addView(colHeader("CH", dp(150)))
        sheetCols.addView(colHeader("ON NOW", 0, 1.25f))
        sheetCols.addView(colHeader("NEXT", 0, 1f))
        val now = System.currentTimeMillis()
        channels.forEachIndexed { i, ch ->
            val list = if (i == channelIdx && entries.isNotEmpty()) entries else app.repo.cached(ch)
            val cur = Scheduler.entryAt(list, now)
            val next = cur?.let { Scheduler.nextAfter(list, it) }
            val row = guideRow(current = i == channelIdx)
            row.tag = cur

            // Channel: big light number + name.
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT)
                addView(cell("%02d".format(ch.number), 24f, font = "sans-serif-light", colors = rowText).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                addView(cell(ch.shortName.uppercase(), 11f, font = "sans-serif-condensed", colors = rowDim, spacing = 0.08f, maxLines = 2))
            })
            // Now: title + live progress.
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(20) }
                if (cur == null) {
                    addView(cell("Loading…", 15f, colors = rowDim))
                } else {
                    addView(cell(cur.movie.name, 16f, font = "sans-serif-medium", colors = rowText))
                    addView(liveBar((now - cur.startMs).toFloat() / (cur.endMs - cur.startMs)))
                }
            })
            // Next: time + title.
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (next != null) {
                    addView(cell(timeFmt.format(Date(next.startMs)), 13f, font = "sans-serif-light", colors = rowDim).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.WRAP_CONTENT)
                    })
                    addView(cell(next.movie.name, 14f, colors = rowText2))
                }
            })
            row.setOnClickListener {
                closeSheet(backToOsd = false)
                setChannel(i)
            }
            sheetList.addView(row.inheritFocusState())
        }
    }

    private fun renderSchedule() {
        val ch = channel()
        sheetTitle.text = "%02d  ·  %s".format(ch.number, ch.name.uppercase())
        sheetHint.text = "BACK  close"
        sheetCols.addView(colHeader("TIME", dp(150)))
        sheetCols.addView(colHeader("TITLE", 0, 1f))
        sheetCols.addView(colHeader("RATING", dp(80)))
        sheetCols.addView(colHeader("LENGTH", dp(80)))
        val now = System.currentTimeMillis()
        val upcoming = entries.filter { it.endMs > now }
        for (e in upcoming) {
            val onNow = e.contains(now)
            val row = guideRow(current = onNow)
            row.tag = e
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT)
                addView(cell(timeFmt.format(Date(e.startMs)), 20f, font = "sans-serif-light", colors = rowText))
                if (onNow) addView(cell("ON NOW", 10f, font = "sans-serif-condensed", colors = rowAccent, spacing = 0.15f, bold = true))
            })
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(16) }
                addView(cell(e.movie.name + (e.movie.year?.let { "  ($it)" } ?: ""), 16f, font = "sans-serif-medium", colors = rowText))
                if (onNow) addView(liveBar((now - e.startMs).toFloat() / (e.endMs - e.startMs)))
            })
            row.addView(cell(e.movie.rating?.let { "★ $it" } ?: "–", 14f, colors = rowText2).apply {
                layoutParams = LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            row.addView(cell(if (e.movie.runtimeMin > 0) "${e.movie.runtimeMin} min" else "–", 14f, colors = rowText2).apply {
                layoutParams = LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            sheetList.addView(row.inheritFocusState())
        }
        if (upcoming.size < ScheduleRepository.UPCOMING_GUIDE && sheetJob?.isActive != false) {
            sheetList.addView(cell("Planning more of the line-up…", 13f, colors = rowDim).apply { setPadding(dp(16), dp(14), 0, 0) })
        }
    }

    /** Bottom strip: title, facts, synopsis and crew for the focused row. */
    private fun showDetail(e: ScheduleEntry?) {
        if (e == null) {
            sheetDetail.visibility = View.INVISIBLE
            return
        }
        sheetDetail.visibility = View.VISIBLE
        val m = e.movie
        detailTitle.text = m.name
        detailMeta.text = listOfNotNull(
            "${timeFmt.format(Date(e.startMs))} – ${timeFmt.format(Date(e.endMs))}",
            m.year,
            m.runtimeMin.takeIf { it > 0 }?.let { "$it min" },
            m.rating?.let { "★ $it" },
            m.genres.take(2).takeIf { it.isNotEmpty() }?.joinToString(" / "),
        ).joinToString("    ")
        val info = app.meta.cached(m.imdbId)
        detailDesc.text = info?.description ?: ""
        detailCrew.text = info?.crew() ?: ""
    }

    /** Make sure every channel knows what's on now, then fetch descriptions. */
    private suspend fun loadChannels() {
        val now = System.currentTimeMillis()
        coroutineScopeIO {
            channels.map { ch ->
                async {
                    val list = runCatching {
                        val cached = app.repo.cached(ch)
                        if (Scheduler.entryAt(cached, now) != null) cached else app.repo.schedule(ch)
                    }.getOrDefault(emptyList())
                    Scheduler.entryAt(list, now)?.let { app.meta.get(it.movie.imdbId) }
                }
            }.awaitAll()
        }
        if (sheetMode == Sheet.CHANNELS) renderSheet()
    }

    /** Plan further ahead for the guide, fetching descriptions as we go. */
    private suspend fun loadSchedule() {
        val ch = channel()
        coroutineScopeIO {
            entries.filter { it.endMs > System.currentTimeMillis() }.map { async { app.meta.get(it.movie.imdbId) } }.awaitAll()
        }
        if (sheetMode == Sheet.SCHEDULE) renderSheet()
        val longer = runCatching { app.repo.schedule(ch, upcoming = ScheduleRepository.UPCOMING_GUIDE) }
            .onFailure { L.w(TAG, "guide extend failed", it) }.getOrNull()
        if (longer != null && ch == channel()) entries = longer
        coroutineScopeIO {
            entries.filter { it.endMs > System.currentTimeMillis() }.map { async { app.meta.get(it.movie.imdbId) } }.awaitAll()
        }
        sheetJob = null
        if (sheetMode == Sheet.SCHEDULE) renderSheet()
    }

    private suspend fun <T> coroutineScopeIO(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
        withContext(Dispatchers.IO) { block() }

    // Row text colours invert when the row has focus (white bar, dark text).
    private fun states(focused: Int, normal: Int) = android.content.res.ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(focused, normal),
    )
    private val rowText by lazy { states(0xFF0B0D12.toInt(), 0xFFF2F2F2.toInt()) }
    private val rowText2 by lazy { states(0xFF2A2D35.toInt(), 0xCCFFFFFF.toInt()) }
    private val rowDim by lazy { states(0xFF4A4E58.toInt(), 0x8CFFFFFF.toInt()) }
    private val rowAccent by lazy { states(0xFFB36B00.toInt(), getColor(R.color.accent)) }

    private fun guideRow(current: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        isFocusable = true
        isClickable = true
        setBackgroundResource(if (current) R.drawable.row_current_bg else R.drawable.row_bg)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        minimumHeight = dp(58)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        onFocusChangeListener = View.OnFocusChangeListener { v, has -> if (has) showDetail(v.tag as? ScheduleEntry) }
    }

    private fun colHeader(text: String, width: Int, weight: Float = 0f) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        letterSpacing = 0.18f
        setTextColor(0x73FFFFFF)
        layoutParams = LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
    }

    private fun cell(
        text: String,
        sizeSp: Float,
        font: String = "sans-serif",
        colors: android.content.res.ColorStateList = rowText,
        spacing: Float = 0f,
        bold: Boolean = false,
        maxLines: Int = 1,
    ) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.create(font, if (bold) Typeface.BOLD else Typeface.NORMAL)
        letterSpacing = spacing
        setTextColor(colors)
        isDuplicateParentStateEnabled = true
        this.maxLines = maxLines
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** Every view inside a row follows the row's focused state (so text inverts on the white bar). */
    private fun <T : android.view.ViewGroup> T.inheritFocusState(): T {
        // A parent only forwards its state to children that were flagged *before* being added,
        // so detach, flag and re-attach each one.
        fun walk(g: android.view.ViewGroup) {
            for (i in 0 until g.childCount) {
                val c = g.getChildAt(i)
                if (c is android.view.ViewGroup) walk(c)
                val lp = c.layoutParams
                g.removeViewAt(i)
                c.isDuplicateParentStateEnabled = true
                g.addView(c, i, lp)
            }
        }
        walk(this)
        refreshDrawableState()
        return this
    }

    /** Thin live-progress line under the title. */
    private fun liveBar(fraction: Float) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(6) }
        val f = fraction.coerceIn(0f, 1f)
        addView(View(context).apply {
            setBackgroundResource(R.drawable.live_fill)
            isDuplicateParentStateEnabled = true
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, f))
        addView(View(context).apply {
            setBackgroundResource(R.drawable.live_track)
            isDuplicateParentStateEnabled = true
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - f))
        isDuplicateParentStateEnabled = true
    }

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

    /** Logs work that holds up the UI thread long enough to notice. */
    private inline fun <T> timed(what: String, block: () -> T): T {
        val t0 = SystemClock.uptimeMillis()
        return block().also {
            val ms = SystemClock.uptimeMillis() - t0
            if (ms > SLOW_UI_MS) L.w(TAG, "slow UI: $what took $ms ms")
        }
    }

    /** Logs how long after the key press its result reached the screen. */
    private fun logKeyLatency(event: KeyEvent) {
        val handled = SystemClock.uptimeMillis() - event.eventTime
        playerView.rootView.postOnAnimation {
            playerView.post {
                val drawn = SystemClock.uptimeMillis() - event.eventTime
                L.i(TAG, "key ${event.keyCode}: handled after $handled ms, drawn after $drawn ms")
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down && event.repeatCount == 0) logKeyLatency(event)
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
        // Back is handled here (on key-down, swallowing the key-up) so it behaves the same on every TV.
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (!down) return true
            when {
                sheetMode != Sheet.NONE -> closeSheet(backToOsd = true)
                osd.visibility == View.VISIBLE -> hideOsd()
                else -> finish()
            }
            swallowUp = code
            return true
        }
        if (sheetMode != Sheet.NONE) {
            // The guide is a single column: left/right would only jump focus somewhere odd.
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) return true
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                // Only a full press made inside the guide picks a row (never the release of the
                // press that opened it).
                if (down) {
                    if (event.repeatCount == 0) okArmed = true
                } else if (okArmed) {
                    okArmed = false
                    (0 until sheetList.childCount).map { sheetList.getChildAt(it) }.firstOrNull { it.hasFocus() }?.performClick()
                }
                return true
            }
            return super.dispatchKeyEvent(event) // up/down browse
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
