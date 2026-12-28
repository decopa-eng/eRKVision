package dev.jdtech.jellyfin.player.local.engine.mpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.core.content.getSystemService
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AudioAttributes
import androidx.media3.common.BasePlayer
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Player.Commands
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ListenerSet
import androidx.media3.common.util.Size
import androidx.media3.common.util.Util
import dev.jdtech.jellyfin.application.log.service.PlaybackLog
import dev.jdtech.jellyfin.player.local.mapping.startAudioLanguage
import dev.jdtech.jellyfin.settings.domain.Constants
import dev.jdtech.jellyfin.player.local.engine.SessionAudioDelayPreview
import dev.jdtech.jellyfin.player.local.engine.EngineChangeNativeReadback
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MPVLib.MpvEvent
import dev.jdtech.mpv.MPVLib.MpvFormat
import dev.jdtech.mpv.setLogcatLevel
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

class MPVPlayer(
    context: Context,
    private val audioAttributes: AudioAttributes = AudioAttributes.DEFAULT,
    private val handleAudioFocus: Boolean = true,
    private var trackSelectionParameters: TrackSelectionParameters =
        TrackSelectionParameters.DEFAULT,
    private val seekBackIncrement: Long = C.DEFAULT_SEEK_BACK_INCREMENT_MS,
    private val seekForwardIncrement: Long = C.DEFAULT_SEEK_FORWARD_INCREMENT_MS,
    private val pauseAtEndOfMediaItems: Boolean = false,
    private val videoOutput: String = "gpu-next",
    // Mirrors AppPreferences.playerMpvAo — see the CE divergence note there (issue #52).
    // Never observed in practice: PlayerViewModel always passes the stored preference.
    audioOutput: String = Constants.MpvAudioOutput.AUDIOTRACK,
    hwDec: String = "mediacodec",
    private val matchRefreshRate: Boolean = false,
    subtitleOptions: Map<String, String> = emptyMap(),
    subtitleHttpClient: OkHttpClient? = null,
    enableAudioDelayPreview: Boolean = false,
    private val enableContentAudioDelayPreview: Boolean = false,
    deferInitialAudioFocus: Boolean = false,
) : BasePlayer(), MPVLib.EventObserver, AudioManager.OnAudioFocusChangeListener {
    private val mpvLib: MPVLib

    /** CE (#460): the libmpv calls after init run here, not on the main thread. */
    private val calls = MpvCallQueue()
    private val audioDelayPreview = if (enableAudioDelayPreview) MpvAudioDelayPreview(calls) else null

    /**
     * CE (#460): every [MPVLib] call after init goes through this, so the main thread never waits
     * for mpv's core: commands and setters are posted in order, getters wait a bounded time.
     */
    private val mpv = MpvCalls()

    private inner class MpvCalls {
        fun command(command: Array<String>) = calls.post { mpvLib.command(command) }

        fun setOptionString(name: String, value: String) = calls.post {
            mpvLib.setOptionString(name, value)
        }

        fun setPropertyBoolean(name: String, value: Boolean) = calls.post {
            mpvLib.setPropertyBoolean(name, value)
        }

        fun setPropertyString(name: String, value: String) = calls.post {
            mpvLib.setPropertyString(name, value)
        }

        fun setPropertyDouble(name: String, value: Double) = calls.post {
            mpvLib.setPropertyDouble(name, value)
        }

        fun setPropertyInt(name: String, value: Int) = calls.post {
            mpvLib.setPropertyInt(name, value)
        }

        fun requestAudioDelayPreview(
            preview: MpvAudioDelayPreview, paths: Set<String>, delayMs: Int, result: (Int?) -> Unit,
        ): Boolean = preview.request(
            paths = paths, delayMs = delayMs,
            nativePath = { mpvLib.getPropertyString("path") },
            nativeCount = { mpvLib.getPropertyInt("playlist-count") },
            format = { mpvLib.getPropertyString("audio-out-params/format") },
            set = { mpvLib.setPropertyDouble("audio-delay", it) },
            read = { mpvLib.getPropertyDouble("audio-delay") },
            deliver = { action -> post(action) }, result = result,
        )

        fun resetAudioDelayPreview(preview: MpvAudioDelayPreview) {
            preview.reset { mpvLib.setPropertyDouble("audio-delay", 0.0) }
        }

        fun attachSurface(surface: Surface) = calls.post { mpvLib.attachSurface(surface) }

        fun detachSurface() = calls.post { mpvLib.detachSurface() }

        /**
         * CE (#833): selects the playing subtitle track again, so mpv decodes it anew as when it is
         * picked during playback. Read and both sets in one go, after the calls before it.
         */
        fun reselectSubtitleTrack() = calls.post {
            val sid = mpvLib.getPropertyString("sid")
            if (sid?.toIntOrNull() != null) {
                mpvLib.setPropertyString("sid", "no")
                mpvLib.setPropertyString("sid", sid)
            }
        }

        fun getPropertyBoolean(name: String): Boolean? = calls.read {
            mpvLib.getPropertyBoolean(name)
        }

        fun getPropertyInt(name: String): Int? = calls.read { mpvLib.getPropertyInt(name) }

        fun getPropertyDouble(name: String): Double? = calls.read { mpvLib.getPropertyDouble(name) }

        fun getPropertyString(name: String): String? = calls.read { mpvLib.getPropertyString(name) }
    }

    private val audioManager: AudioManager by lazy { context.getSystemService()!! }
    private val audioFocusInterruption = MpvAudioFocusInterruption()
    private lateinit var audioFocusRequest: AudioFocusRequestCompat
    private val handler: Handler = Handler(context.mainLooper)
    private val appContext: Context = context.applicationContext
    private var becomingNoisyRegistered = false
    private var currentSurface: Surface? = null
    private var boundSurfaceHolder: SurfaceHolder? = null
    private var stagingTexture: SurfaceTexture? = null
    private var stagingSurface: Surface? = null
    private var currentFrameRate: Float = 0f

    /**
     * Set by [release]. After it every [MPVLib] call throws, and the activity's window, and with it
     * the SurfaceView, is torn down after the view model has released the player (#318).
     */
    private var released = false
    private var engineChangeLoadEpoch = 0L

    // Headphones were unplugged: pause rather than carry on over the speaker.
    private val becomingNoisyReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
                mpv.setPropertyBoolean("pause", true)
                setPlayerStateAndNotifyIfChanged(
                    playWhenReady = false,
                    playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
                )
            }
        }

    /**
     * A file that never reaches FILE_LOADED failed to open, unless mpv gives another reason than an
     * error for its END_FILE ([eventEndFile]); its error line can come before or after END_FILE
     * (#446, see [MpvLoadState]).
     */
    private val logObserver =
        object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                // CE (#961): mpv's and FFmpeg's warnings and errors, for the playback log in About.
                Timber.tag("mpv").d(PlaybackLog.safeDiagnosticText("${mpvLevelName(level)} $prefix: ${text.trim()}"))
                if (MpvErrorRecovery.shouldCollectFailureLog(prefix, level, text)) {
                    post {
                        val message = "$prefix: ${text.trim()}"
                        when (loadState.errorLogged(message)) {
                            MpvLoadState.Logged.KEPT -> Unit
                            // #576: the line the failure was held for.
                            MpvLoadState.Logged.COMPLETES_FAILURE -> {
                                handler.removeCallbacks(loadErrorHoldTimeout)
                                onLoadError(loadState.failure)
                            }
                            MpvLoadState.Logged.AFTER_FAILURE ->
                                Timber.w("mpv, after the failed load: ${PlaybackLog.safeDiagnosticText(message)}")
                        }
                        streamBreak.onErrorLog(prefix, text, SystemClock.elapsedRealtime())
                    }
                }
            }
        }

    /**
     * CE (#707): FFmpeg's lines (tcp, http) come from the process' [MpvFfmpegLog], not from this
     * player's mpv, which holds FFmpeg's log only when [MpvFfmpegLog] could not start.
     */
    private val ffmpegLog: MpvFfmpegLog?

    private val ffmpegLogSink = MpvFfmpegLog.Sink { prefix, level, text ->
        logObserver.logMessage(prefix, level, text)
    }

    private constructor(
        builder: Builder,
    ) : this(
        context = builder.context,
        audioAttributes = builder.audioAttributes,
        handleAudioFocus = builder.handleAudioFocus,
        trackSelectionParameters = builder.trackSelectionParameters,
        seekBackIncrement = builder.seekBackIncrementMs,
        seekForwardIncrement = builder.seekForwardIncrementMs,
        pauseAtEndOfMediaItems = builder.pauseAtEndOfMediaItems,
        videoOutput = builder.videoOutput,
        audioOutput = builder.audioOutput,
        hwDec = builder.hwDec,
        matchRefreshRate = builder.matchRefreshRate,
        subtitleOptions = builder.subtitleOptions,
        subtitleHttpClient = builder.subtitleHttpClient,
        enableAudioDelayPreview = builder.audioDelayPreview != SessionAudioDelayPreview.DISABLED,
        enableContentAudioDelayPreview = builder.audioDelayPreview == SessionAudioDelayPreview.LOCAL_FILE_AND_CONTENT,
        deferInitialAudioFocus = builder.deferInitialAudioFocus,
    )

    class Builder(val context: Context) {
        var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT
            private set

        var handleAudioFocus: Boolean = true
            private set

        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
            private set

        var seekBackIncrementMs: Long = C.DEFAULT_SEEK_BACK_INCREMENT_MS
            private set

        var seekForwardIncrementMs: Long = C.DEFAULT_SEEK_FORWARD_INCREMENT_MS
            private set

        var pauseAtEndOfMediaItems: Boolean = false
            private set

        var videoOutput: String = "gpu-next"
            private set

        var audioOutput: String = Constants.MpvAudioOutput.AUDIOTRACK
            private set

        var hwDec: String = "mediacodec"
            private set

        var matchRefreshRate: Boolean = false
            private set

        var subtitleOptions: Map<String, String> = emptyMap()
            private set

        var subtitleHttpClient: OkHttpClient? = null
            private set

        internal var deferInitialAudioFocus = false
            private set

        internal fun setDeferInitialAudioFocus(defer: Boolean) = apply {
            deferInitialAudioFocus = defer
        }

        internal var audioDelayPreview = SessionAudioDelayPreview.DISABLED
            private set

        internal fun setAudioDelayPreview(mode: SessionAudioDelayPreview) = apply {
            audioDelayPreview = mode
        }

        fun setAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) =
            apply {
                this.audioAttributes = audioAttributes
                this.handleAudioFocus = handleAudioFocus
            }

        fun setTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters) =
            apply {
                this.trackSelectionParameters = trackSelectionParameters
            }

        fun setSeekBackIncrementMs(seekBackIncrementMs: Long) = apply {
            this.seekBackIncrementMs = seekBackIncrementMs
        }

        fun setSeekForwardIncrementMs(seekForwardIncrementMs: Long) = apply {
            this.seekForwardIncrementMs = seekForwardIncrementMs
        }

        fun setPauseAtEndOfMediaItems(pauseAtEndOfMediaItems: Boolean) = apply {
            this.pauseAtEndOfMediaItems = pauseAtEndOfMediaItems
        }

        fun setVideoOutput(videoOutput: String) = apply { this.videoOutput = videoOutput }

        fun setAudioOutput(audioOutput: String) = apply { this.audioOutput = audioOutput }

        fun setHwDec(hwDec: String) = apply { this.hwDec = hwDec }

        fun setMatchRefreshRate(matchRefreshRate: Boolean) = apply {
            this.matchRefreshRate = matchRefreshRate
        }

        /** CE (#300, #308): see [mpvSubtitleOptions]. */
        fun setSubtitleOptions(subtitleOptions: Map<String, String>) = apply {
            this.subtitleOptions = subtitleOptions
        }

        /**
         * CE (#711): downloads the subtitle files, see [MpvSubtitleFiles]: the API's client, so
         * they go the way the API calls go. Without it a client of its own downloads them.
         */
        fun setSubtitleHttpClient(client: OkHttpClient) = apply { this.subtitleHttpClient = client }

        fun build() = MPVPlayer(this)
    }

    init {
        val configDir = File(context.filesDir, "mpv")
        val cacheDir = File(context.cacheDir, "mpv")

        setupDirectories(context, configDir, cacheDir)
        // Prepare trust before allocating the native player. Failure must not disable verification.
        val tlsCaFile = MpvTlsTrust.caFile(cacheDir)

        // CE (#707): before this player's mpv, so that one never holds FFmpeg's log.
        ffmpegLog = MpvFfmpegLog.shared(context)

        mpvLib =
            MPVLib.create(context) ?: throw IllegalStateException("MPVLib.create() returned null")

        // The wrapper sends mpv's messages from "v" up to the log observer and to logcat, and
        // verbose ones include the URLs mpv opens, with the Jellyfin token. The log observer only
        // acts on errors and explicit HTTP status warnings, so warnings are enough.
        mpvLib.requestLogMessages("warn")
        // #1280: an error line has the URL too ("stream: Failed to open <URL>"), and the wrapper
        // prints what it gets to logcat itself, in a release build as well. Nothing of mpv's goes
        // to logcat from there: the log observer has every line, and what the app prints of them
        // goes through Timber, which is redacted or silent in a release build.
        mpvLib.setLogcatLevel(MPVLib.MpvLogLevel.MPV_LOG_LEVEL_NONE)

        // General
        // Do not allow an arbitrary mpv.conf to undo the managed transport-security options.
        mpvLib.setOptionString("config", "no")
        mpvLib.setOptionString("config-dir", configDir.path)
        for (opt in arrayOf("gpu-shader-cache-dir", "icc-cache-dir")) mpvLib.setOptionString(
            opt,
            cacheDir.path,
        )
        mpvLib.setOptionString("profile", "fast")
        mpvLib.setOptionString("vo", videoOutput)
        mpvLib.setOptionString("ao", audioOutput)
        mpvLib.setOptionString("gpu-context", "android")
        mpvLib.setOptionString("opengl-es", "yes")

        // Hardware video decoding
        mpvLib.setOptionString("hwdec", hwDec)
        mpvLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")

        // AV1 film grain on the CPU (dav1d) when mpv decodes in software. With gpu-next the
        // default is libplacebo's grain shader, which is not safe on every GPU: in libplacebo
        // 7.360.1 it flipped the luma plane on OpenGL ES (#652, fixed in 7.387.0), and on Mali
        // (tested on a Dimensity 1200, both versions) it fails to compile, so libplacebo drops
        // the grain silently. Hardware decoders apply the grain themselves. mpv.conf overrides it.
        mpvLib.setOptionString("vd-lavc-film-grain", "cpu")

        // Use the platform default trust anchors for native HTTPS. Never retry with verification off.
        mpvLib.setOptionString("tls-ca-file", tlsCaFile.absolutePath)
        mpvLib.setOptionString("tls-verify", "yes")

        // Network through ffmpeg, not mpv 0.42's libcurl backend (on by default with FFmpeg 9).
        // The curl backend ignores network-timeout (#460) and logs its errors as "curl", which
        // MpvStreamBreak and MpvErrorRecovery don't recognise, so a lost connection would no
        // longer be detected. Revisit when those are tested against curl on a real stall.
        mpvLib.setOptionString("curl-enabled", "no")

        // Cache
        mpvLib.setOptionString("cache", "yes")
        mpvLib.setOptionString("cache-pause-initial", "yes")
        mpvLib.setOptionString("demuxer-max-bytes", "64MiB")
        mpvLib.setOptionString("demuxer-max-back-bytes", "32MiB")
        // #460: a read on a dead or starved connection blocks until this timeout before ffmpeg
        // reconnects. mpv's default of 60 s kept playback stuck for over a minute after the
        // network came back. 10 s used up ffmpeg's reconnect attempts during a longer stall; the
        // slowest single transcode request measured on the demo server took 6.4 s.
        mpvLib.setOptionString("network-timeout", "30")

        // Subs
        mpvLib.setOptionString("sub-scale-with-window", "yes")
        mpvLib.setOptionString("sub-use-margins", "no")
        subtitleOptions.forEach { (name, value) -> mpvLib.setOptionString(name, value) }

        // Use the language identity, not the region suffix of a Media3 language tag.
        mpvLanguageOptions(
            trackSelectionParameters.preferredAudioLanguages,
            trackSelectionParameters.preferredTextLanguages,
        ).forEach { (name, value) -> mpvLib.setOptionString(name, value) }

        // Other options
        mpvLib.setOptionString("force-window", "no")
        mpvLib.setOptionString("keep-open", "always")
        mpvLib.setOptionString("save-position-on-quit", "no")
        mpvLib.setOptionString("ytdl", "no")
        mpvLib.setOptionString("audio-set-media-role", "yes")
        if (audioDelayPreview != null) {
            mpvLib.setOptionString("audio-delay", "0")
            mpvLib.setOptionString("reset-on-next-file", "audio-delay")
        }

        mpvLib.init()

        mpvLib.addObserver(this)
        mpvLib.addLogObserver(logObserver)

        // Observe properties
        data class Property(val name: String, val format: Int)
        arrayOf(
                Property("track-list", MpvFormat.MPV_FORMAT_STRING),
                Property("paused-for-cache", MpvFormat.MPV_FORMAT_FLAG),
                Property("eof-reached", MpvFormat.MPV_FORMAT_FLAG),
                Property("seekable", MpvFormat.MPV_FORMAT_FLAG),
                Property("time-pos", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("duration", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("demuxer-cache-time", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("speed", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("playlist-count", MpvFormat.MPV_FORMAT_INT64),
                Property("playlist-current-pos", MpvFormat.MPV_FORMAT_INT64),
            )
            .forEach { (name, format) -> mpvLib.observeProperty(name, format) }

        val audioSessionId = audioManager.generateAudioSessionId()
        if (audioSessionId != AudioManager.ERROR) {
            mpvLib.setPropertyInt("audiotrack-session-id", audioSessionId)
            mpvLib.setPropertyInt("aaudio-session-id", audioSessionId)
        }

        if (handleAudioFocus) {
            audioFocusRequest =
                AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(audioAttributes)
                    .setOnAudioFocusChangeListener(this)
                    .build()
            // A replacement is invisible and paused until explicitly played. It must not
            // interrupt another app or the currently owned player just by being allocated.
            if (deferInitialAudioFocus ||
                AudioManagerCompat.requestAudioFocus(audioManager, audioFocusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            ) {
                mpvLib.setPropertyBoolean("pause", true)
            }
        }

        // CE (#707): last, so a player whose construction failed is never kept in the list.
        ffmpegLog?.add(ffmpegLogSink)
    }

    private fun setupDirectories(context: Context, configDir: File, cacheDir: File) {
        Timber.i("mpv config dir: $configDir")
        Timber.i("mpv cache dir: $cacheDir")

        if (!configDir.exists()) configDir.mkdirs()
        if (!cacheDir.exists()) cacheDir.mkdirs()

        writeFontsConf(context, configDir)
    }

    private fun writeFontsConf(context: Context, configDir: File) {
        val configFile = File(configDir, "fonts.conf")
        if (configFile.exists()) return

        val cacheDir = File(context.cacheDir, "fontconfig")
        if (!cacheDir.exists()) cacheDir.mkdirs()

        val config =
            """
            <fontconfig>
                <dir>/system/fonts/</dir>
                <dir>/product/fonts/</dir>

                <cachedir>${cacheDir.path}</cachedir>

                <alias>
                    <family>serif</family>
                    <prefer><family>Noto Serif</family></prefer>
                </alias>

                <alias>
                    <family>sans-serif</family>
                    <prefer>
                        <family>Roboto</family>
                        <family>Noto Sans</family>
                    </prefer>
                </alias>

                <alias>
                    <family>monospace</family>
                    <prefer><family>Droid Sans Mono</family></prefer>
                </alias>

            </fontconfig>
        """
                .trimIndent()

        try {
            configFile.writeText(config)
        } catch (e: IOException) {
            Timber.w("Failed to write fonts.conf: $e")
        }
    }

    // Listeners and notification.
    private val listeners: ListenerSet<Player.Listener> =
        ListenerSet(context.mainLooper, Clock.DEFAULT) { listener: Player.Listener, flags: FlagSet
            ->
            listener.onEvents(this, Player.Events(flags))
        }
    private val videoListeners = CopyOnWriteArraySet<Player.Listener>()

    /** CE (#453): which item listeners were last told is playing. */
    private val itemTransitions = MpvItemTransitions(listeners)

    /** CE (#445): whether an end of file is a real end or a lost connection. */
    private val streamBreak = MpvStreamBreak()

    /** CE (#1249): the file's duration and seekability, and the timeline change for them. */
    private val fileTimeline = MpvFileTimeline(listeners) { timeline }

    // Internal state.
    private var internalMediaItems = mutableListOf<MediaItem>()

    @Player.State private var playbackState: Int = STATE_IDLE
    private var currentPlayWhenReady: Boolean = false
    @Player.PlaybackSuppressionReason
    private var suppressionReason: Int = PLAYBACK_SUPPRESSION_REASON_NONE

    @Player.RepeatMode private var repeatMode: Int = REPEAT_MODE_OFF
    private var currentTracks: Tracks = Tracks.EMPTY
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT

    // MPV Custom
    private var isPlayerReady: Boolean = false
    private val isSeekable: Boolean
        get() = fileTimeline.seekable

    private var currentMediaItemIndex: Int = 0
    private var currentPositionMs: Long? = null
    private val currentDurationMs: Long?
        get() = fileTimeline.durationMs

    private var currentCacheDurationMs: Long? = null

    /** CE (#869): the position of the item being left until mpv names the next one. */
    private val itemLeftPosition = MpvItemLeftPosition<MediaItem>()

    /**
     * CE (#711): the subtitle files of the item being loaded, which are fetched when wanted instead
     * of all at the start. See [MpvSubtitleFiles].
     */
    private val subtitles = MpvSubtitleFiles()

    /** mpv started the current file, so `sub-add` has a file to add to. */
    private var fileStarted = false

    /** The last track list mpv sent, so the tracks can be listed again when a pick changes them. */
    private var lastTrackList: String? = null

    private val subtitleHttpClient: OkHttpClient =
        (subtitleHttpClient ?: OkHttpClient())
            .newBuilder()
            // The server answers once it has extracted the file's subtitle tracks: minutes on a
            // slow disk. A read that times out is tried again (see onSubtitleDownloaded).
            .readTimeout(SUBTITLE_READ_TIMEOUT_MINUTES, TimeUnit.MINUTES)
            .build()

    /** The subtitle downloads that run, by URL. */
    private val subtitleDownloads = HashMap<String, Call>()

    /**
     * This player's own folder of downloaded subtitle files, under [SUBTITLE_DIR] in the cache: a
     * new player can start while the old one is still being released. Each item's files go when the
     * next item starts, the folder goes with the player, and folders left by a process that died
     * are removed when the next player starts (see [removeStaleSubtitleDirs]).
     */
    private val subtitleDir =
        File(File(context.cacheDir, SUBTITLE_DIR), Uuid.random().toString()).also {
            liveSubtitleDirs += it.name
            removeStaleSubtitleDirs(it.parentFile!!)
        }
    private val subtitleCache = MpvSubtitleCache(subtitleDir)
    private var subtitleDownloadCount = 0
    private var initialIndex: Int = 0
    private var initialSeekTo: Long = 0L

    /** The start options mpv keeps on playlist entries, including when Previous reopens one. */
    private val startPositions = MpvStartPositions<MediaItem>()
    private var loadingMediaItem: MediaItem? = null
    private val seekCompletion = MpvSeekCompletion<MediaItem>()
    private val seekCompletionTimeout = Runnable {
        if (!released && seekCompletion.timedOut(SystemClock.elapsedRealtime())) {
            failPlayback(
                PlaybackException(
                    "mpv did not complete the seek",
                    null,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                ),
                stop = false,
            )
        }
    }
    private var notifiedAvailableCommands: Commands = Commands.EMPTY
    private var playerError: PlaybackException? = null

    /** CE (#446): whether an END_FILE is a failed load. */
    private val loadState = MpvLoadState()

    /**
     * CE (#576): a failed load whose error line never came is reported without one, and (#1314) one
     * whose reason never came with the line it has. Removed by a new load, and by release() with
     * every other callback.
     */
    private val loadErrorHoldTimeout = Runnable {
        if (!released && loadState.holdTimedOut()) onLoadError(loadState.failure)
    }

    /** CE (#474): what prepare() loads after an error. */
    private val errorRecovery = MpvErrorRecovery()

    /**
     * CE (#474): [reloadAfterError] moved mpv's playlist and the new file has not started yet. mpv
     * can report the index in between, which belongs to another item.
     */
    private var reloadingAfterError = false

    /** CE (#460): mpv says it plays, but the position stands still. */
    private val stallWatch = MpvStallWatch()

    /**
     * CE (#460): the player reports BUFFERING because [stallWatch] found playback stalled, not
     * because mpv said so. Cleared by every state mpv reports itself.
     */
    private var stalledBuffering = false

    private val stallCheck =
        object : Runnable {
            override fun run() {
                if (released) return
                checkForStall()
                handler.postDelayed(this, STALL_CHECK_INTERVAL_MS)
            }
        }

    init {
        handler.postDelayed(stallCheck, STALL_CHECK_INTERVAL_MS)
    }

    /**
     * mpv reported a state of its own (a seek, a restart, the cache): the stall time so far no
     * longer counts.
     */
    private fun clearStall() {
        stalledBuffering = false
        stallWatch.reset()
    }

    /**
     * CE (#460): reports BUFFERING while playback should move and does not, READY again when it
     * moves, and after [MpvStallWatch.GIVE_UP_MS] a network error at the position it stood still
     * at. As after a broken stream (#445), mpv is paused on the file and prepare() loads it again,
     * which [NetworkRecovery][dev.jdtech.jellyfin.player.local.domain.NetworkRecovery] does.
     *
     * While mpv itself reports buffering (a seek, `paused-for-cache`), new data counts as progress
     * too, and only the give-up applies: a buffering that neither plays nor gets data for that long
     * ends the same way.
     */
    private fun checkForStall() {
        val playing =
            isPlayerReady &&
                playerError == null &&
                currentPlayWhenReady &&
                suppressionReason == PLAYBACK_SUPPRESSION_REASON_NONE
        val mpvBuffering = playing && playbackState == STATE_BUFFERING && !stalledBuffering
        val expectMoving =
            playing && (playbackState == STATE_READY || playbackState == STATE_BUFFERING)
        if (!expectMoving) {
            stallWatch.reset()
            if (stalledBuffering) {
                // Paused or suppressed while stalled: mpv is not expected to move now.
                stalledBuffering = false
                if (playbackState == STATE_BUFFERING) {
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                }
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val bufferedMs = if (mpvBuffering) currentCacheDurationMs else null
        when (stallWatch.check(currentPositionMs, now, bufferedMs)) {
            MpvStallWatch.Verdict.MOVING ->
                if (stalledBuffering) {
                    stalledBuffering = false
                    Timber.i("mpv playback moves again at $currentPositionMs ms")
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                }
            MpvStallWatch.Verdict.STALLED ->
                if (MpvStallWatch.standsAtEnd(currentPositionMs, currentDurationMs)) {
                    // #1116: played on from a paused seek to the last frame, mpv sets no
                    // eof-reached and stands there; that is the end of the item.
                    Timber.i("mpv stands still at its end ($currentPositionMs ms), ending the item")
                    clearStall()
                    // At a real eof-reached keep-open has paused mpv; here it still plays.
                    mpv.setPropertyBoolean("pause", true)
                    onEndOfFile()
                } else if (!stalledBuffering && !mpvBuffering) {
                    // mpv's own buffering shows already; only the give-up applies to it.
                    stalledBuffering = true
                    Timber.w(
                        "mpv reports playing, but the position stood still at " +
                            "$currentPositionMs ms for ${stallWatch.stillForMs(now)} ms",
                    )
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                }
            MpvStallWatch.Verdict.GIVE_UP -> {
                Timber.e(
                    "mpv playback stood still at $currentPositionMs ms" +
                        (if (mpvBuffering) " while mpv buffered" else "") +
                        ", giving up",
                )
                stalledBuffering = false
                stallWatch.reset()
                failPlayback(
                    PlaybackException(
                        "Playback stalled",
                        null,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    ),
                    stop = false,
                )
            }
        }
    }

    /**
     * mpv reached the end of the file (`eof-reached`), or stands still at it (#1116): end the item,
     * or pause before the next one.
     */
    private fun onEndOfFile() {
        // #445: a lost connection reaches the end of the file too. It must not end the item,
        // report it finished or advance to the next one.
        val outcome = streamBreak.atEndOfFile(currentDurationMs)
        Timber.d("mpv end of file, $streamBreak, duration $currentDurationMs, broken=${outcome is MpvStreamBreak.Outcome.Broken}")
        if (outcome is MpvStreamBreak.Outcome.Broken) {
            onStreamBroken(outcome)
            return
        }
        if (currentMediaItemIndex < (internalMediaItems.size - 1)) {
            if (pauseAtEndOfMediaItems) {
                setPlayerStateAndNotifyIfChanged(
                    playWhenReady = false,
                    playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                    playbackState = STATE_READY,
                )
            } else {
                val oldPosition = currentPositionInfo()
                prepareMediaItem(currentMediaItemIndex + 1)
                notifyPositionDiscontinuity(
                    oldPosition,
                    positionInfo(currentMediaItemIndex + 1, initialSeekTo),
                    DISCONTINUITY_REASON_AUTO_TRANSITION,
                )
                play()
            }
        } else {
            // End the experimental offset ownership without resetting the player timeline.
            resetAudioDelayPreview()
            setPlayerStateAndNotifyIfChanged(
                playWhenReady = false,
                playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                playbackState = STATE_ENDED,
            )
            // No reset: like ExoPlayer the player stays ENDED until a seek or a new prepare, and
            // a seek must still reach mpv.
        }
    }

    // mpv events

    /**
     * Runs an mpv callback on the main thread, unless the player was released before it got there:
     * mpv is gone then and every [MPVLib] call throws (#318).
     */
    private fun post(block: () -> Unit) {
        handler.post { if (!released) block() }
    }

    override fun eventProperty(property: String) {
        // Nothing to do...
    }

    override fun eventProperty(property: String, value: String) {
        post {
            when (property) {
                "track-list" -> {
                    val hadVideo = currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                    lastTrackList = value
                    // CE (#711): a picked subtitle file that mpv has now, or the default one.
                    subtitles.onTrackList(mpvTracks(value))?.let {
                        selectTrack(MPVTrackType.SUBTITLE, it)
                    }
                    val newTracks = getTracks(value, subtitles)
                    currentTracks = newTracks
                    // The selected video track's frame rate, not the last video group's:
                    // mpv also lists attached pictures as 1fps video tracks.
                    val fps = selectedVideoFrameRate(newTracks)
                    if (fps != null) {
                        currentFrameRate = fps
                        applyFrameRateToSurface(currentSurface, fps)
                    }
                    listeners.sendEvent(EVENT_TRACKS_CHANGED) { listener ->
                        listener.onTracksChanged(currentTracks)
                    }
                    // PlayerView covers the surface with a black shutter while no video track is
                    // selected, and only lifts it on onRenderedFirstFrame.
                    if (
                        isPlayerReady && !hadVideo && newTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                    ) {
                        for (videoListener in videoListeners) {
                            videoListener.onRenderedFirstFrame()
                        }
                    }
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        post {
            when (property) {
                "eof-reached" -> {
                    // #474: after a break mpv holds the file paused at its end; a video reinit
                    // (the surface coming back) reaches the end again, which is no new error.
                    if (value && isPlayerReady && playerError == null) onEndOfFile()
                }
                "paused-for-cache" -> {
                    if (isPlayerReady) {
                        clearStall()
                        if (value) {
                            setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                        } else {
                            setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                        }
                    }
                }
                "seekable" -> {
                    fileTimeline.seekableChanged(value)
                    listeners.flushEvents()
                    notifyAvailableCommandsIfChanged()
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Long) {
        post {
            when (property) {
                "playlist-count" -> {
                    listeners.sendEvent(EVENT_TIMELINE_CHANGED) { listener ->
                        listener.onTimelineChanged(
                            timeline,
                            TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED,
                        )
                    }
                    notifyAvailableCommandsIfChanged()
                }
                "playlist-current-pos" -> {
                    // #474: after an error mpv may move on to the next entry before it is
                    // stopped. The item stays the one the error is on until prepare() or a seek
                    // to another item clears the error. #576: also while the error waits for
                    // mpv's error line, when there is no playerError yet.
                    if (
                        value < 0 || playerError != null || reloadingAfterError || loadState.failed
                    ) {
                        return@post
                    }
                    val indexChanged = currentMediaItemIndex != value.toInt()
                    if (indexChanged) itemLeftPosition.clear()
                    currentMediaItemIndex = value.toInt()
                    itemTransitions.currentPositionChanged(timeline, currentMediaItem, indexChanged)
                    listeners.flushEvents()
                    notifyAvailableCommandsIfChanged()
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Double) {
        post {
            when (property) {
                // Doubles, not INT64: mpv rounds an INT64 observation to whole seconds.
                "time-pos" -> {
                    // #445: after a lost connection mpv jumps to the last frame; the position
                    // stays where playback broke.
                    if (playerError == null) {
                        currentPositionMs = (value * C.MILLIS_PER_SECOND).toLong()
                        streamBreak.onPosition(currentPositionMs!!, currentDurationMs)
                    }
                }
                "duration" -> {
                    fileTimeline.durationChanged((value * C.MILLIS_PER_SECOND).toLong())
                    listeners.flushEvents()
                }
                "demuxer-cache-time" -> {
                    currentCacheDurationMs = (value * C.MILLIS_PER_SECOND).toLong()
                    streamBreak.onBufferedEnd(
                        currentCacheDurationMs!!,
                        SystemClock.elapsedRealtime(),
                    )
                }
                "speed" -> {
                    playbackParameters = playbackParameters.withSpeed(value.toFloat())
                    listeners.sendEvent(EVENT_PLAYBACK_PARAMETERS_CHANGED) { listener ->
                        listener.onPlaybackParametersChanged(playbackParameters)
                    }
                }
            }
        }
    }

    /**
     * CE (#786): mpv's reason for the END_FILE that [event] gets next. libmpv calls this just
     * before event(MPV_EVENT_END_FILE) on the same thread, and both go through [post], so the
     * reason is there when the END_FILE branch runs.
     */
    override fun eventEndFile(reason: Int, error: Int) {
        post {
            Timber.d("mpv END_FILE reason=$reason error=$error")
            loadState.endFileReason(reason, error)
        }
    }

    override fun event(eventId: Int) {
        post {
            when (eventId) {
                MpvEvent.MPV_EVENT_START_FILE -> {
                    resetAudioDelayPreview()
                    reloadingAfterError = false
                    loadState.startFile()
                    streamBreak.reset()
                    if (!isPlayerReady) {
                        fileStarted = true
                        // CE (#711): the subtitle files that are there already; the others follow
                        // when they are downloaded.
                        addSubtitleFiles()
                    }
                }
                MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    loadState.fileLoaded()
                    errorRecovery.fileLoaded()
                    // CE (#1249): a timeline change, so the controls show the new file's duration
                    // and seek bar also while paused, before the available commands.
                    fileTimeline.fileLoaded(
                        durationMs =
                            mpv.getPropertyDouble("duration")?.times(C.MILLIS_PER_SECOND)?.toLong(),
                        seekable = mpv.getPropertyBoolean("seekable") == true,
                    )
                    listeners.flushEvents()
                    notifyAvailableCommandsIfChanged()
                }
                // Position discontinuities are reported from seekTo() (and the end-of-file
                // auto-advance), not here: mpv also raises this event for the internal start
                // position seek below, which must not look like a seek to listeners.
                MpvEvent.MPV_EVENT_SEEK -> {
                    clearStall()
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                }
                MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    clearSeekCompletion()
                    clearStall()
                    if (!isPlayerReady) {
                        isPlayerReady = true
                        val seeked =
                            if (startPositions.needsSeek(loadingMediaItem, initialSeekTo)) {
                                if (
                                    startPositions.correctsRetainedStart(
                                        loadingMediaItem,
                                        initialSeekTo,
                                    )
                                ) {
                                    seekCompletion.awaitRestart(
                                        SystemClock.elapsedRealtime(),
                                        loadingMediaItem,
                                    )
                                    handler.postDelayed(
                                        seekCompletionTimeout,
                                        MpvStallWatch.GIVE_UP_MS,
                                    )
                                }
                                applyInitialSeek()
                            } else {
                                // mpv opened at the requested position already.
                                initialSeekTo = 0L
                                false
                            }
                        // Until now setPlayWhenReady only recorded the flag, and mpv kept the pause
                        // state of the previous file (or none), so apply it both ways.
                        val play =
                            playWhenReady &&
                                playbackSuppressionReason == PLAYBACK_SUPPRESSION_REASON_NONE
                        if (play) Timber.d("Starting playback...")
                        mpv.setPropertyBoolean("pause", !play)
                        for (videoListener in videoListeners) {
                            videoListener.onRenderedFirstFrame()
                        }
                        // #303: without a seek no second restart follows, and that restart was
                        // the only thing that set READY, so the player stayed BUFFERING forever.
                        if (!seeked) {
                            setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                        }
                    } else {
                        setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                    }
                }
                MpvEvent.MPV_EVENT_END_FILE -> {
                    Timber.d(
                        "mpv END_FILE: fileLoaded=${loadState.fileLoaded}, " +
                            "endFileExpected=${loadState.endFileExpected}",
                    )
                    val end = loadState.endFile {
                        mpv.getPropertyInt("playlist-playing-pos").also {
                            Timber.d("mpv END_FILE: mpv is on playlist entry $it")
                        }
                    }
                    when (end) {
                        MpvLoadState.End.NOT_A_FAILURE -> Unit
                        MpvLoadState.End.FAILED -> onLoadError(loadState.failure)
                        MpvLoadState.End.HOLD -> {
                            // #576: mpv's error lines come after END_FILE here. mpv is stopped
                            // now, so it does not play on; the report waits for the line that
                            // says why (#1314).
                            Timber.d("mpv could not open the file, waiting for its error line")
                            mpv.command(arrayOf("stop", "keep-playlist"))
                            handler.removeCallbacks(loadErrorHoldTimeout)
                            handler.postDelayed(loadErrorHoldTimeout, MpvLoadState.HOLD_MS)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * mpv could not open the current file. Reported like ExoPlayer does: the error, then IDLE, with
     * playWhenReady kept. mpv moves on to the next playlist entry by itself after a failure, so it
     * is stopped here; prepare() loads the playlist again.
     */
    private fun onLoadError(failure: MpvLoadState.Failure) {
        val message = failure.message
        val diagnostic = message?.let { PlaybackLog.safeDiagnosticText(it) }
        // #446: without an error line the message stays null, so the UI shows its own
        // (localized) text instead of an English sentence from here.
        Timber.e(
            "mpv could not open the file: ${diagnostic ?: "no error logged before END_FILE"}" +
                " (mpv error ${failure.mpvError})",
        )
        // #474: a reload after a network error that fails is a network error again.
        // #576: so is a first load that could not connect.
        val errorCode = errorRecovery.loadErrorCode(message, failure.errors, failure.mpvError)
        failPlayback(PlaybackException(diagnostic, null, errorCode))
    }

    /**
     * #445: the stream broke during playback ([MpvStreamBreak]). Reported like ExoPlayer does: a
     * stream error and IDLE, at the position where playback broke, which progress and stop reports
     * then carry. No ENDED, so the item is not reported finished and nothing advances.
     *
     * #474: mpv is paused on the file, not stopped, so the last frame stays as on ExoPlayer.
     * keep-open holds it at the end of the file; prepare() loads it again.
     */
    private fun onStreamBroken(broken: MpvStreamBreak.Outcome.Broken) {
        val diagnostic = PlaybackLog.safeDiagnosticText(broken.message)
        Timber.e(
            "mpv lost the stream at ${broken.positionMs} / $currentDurationMs ms: $diagnostic",
        )
        currentPositionMs = broken.positionMs
        failPlayback(
            PlaybackException(
                diagnostic,
                null,
                broken.errorCode,
            ),
            stop = false,
        )
    }

    /**
     * Stops mpv on its current file, or with [stop] false pauses it there, and reports [error],
     * then IDLE.
     */
    private fun failPlayback(error: PlaybackException, stop: Boolean = true) {
        resetAudioDelayPreview()
        clearSeekCompletion()
        playerError = error
        itemLeftPosition.clear()
        errorRecovery.onError(currentMediaItemIndex, error.errorCode)
        loadState.expectEndFile()
        if (stop) {
            mpv.command(arrayOf("stop", "keep-playlist"))
        } else {
            mpv.setPropertyBoolean("pause", true)
        }
        listeners.queueEvent(EVENT_PLAYER_ERROR) { listener ->
            listener.onPlayerErrorChanged(error)
            listener.onPlayerError(error)
        }
        setPlayerStateAndNotifyIfChanged(playbackState = STATE_IDLE)
    }

    /** The broadcast only matters while playing, so it is only received then. */
    private fun setBecomingNoisyRegistered(registered: Boolean) {
        if (registered == becomingNoisyRegistered) return
        becomingNoisyRegistered = registered
        if (registered) {
            Util.registerReceiverNotExported(
                appContext,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            )
        } else {
            appContext.unregisterReceiver(becomingNoisyReceiver)
        }
    }

    private fun setPlayerStateAndNotifyIfChanged(
        playWhenReady: Boolean = getPlayWhenReady(),
        @Player.PlayWhenReadyChangeReason
        playWhenReadyChangeReason: Int = PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        @Player.State playbackState: Int = getPlaybackState(),
        @Player.PlaybackSuppressionReason suppression: Int = suppressionReason,
    ) {
        var playerStateChanged = false
        val wasPlaying = isPlaying
        if (suppression != suppressionReason) {
            suppressionReason = suppression
            listeners.queueEvent(EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED) { listener ->
                listener.onPlaybackSuppressionReasonChanged(suppression)
            }
        }
        // An error holds the player in IDLE until prepare(): mpv's events for the file it was
        // stopped on (a seek, a restart, the cache) can still arrive after it.
        val state = if (playerError != null) STATE_IDLE else playbackState
        if (state != getPlaybackState()) {
            this.playbackState = state
            listeners.queueEvent(EVENT_PLAYBACK_STATE_CHANGED) { listener ->
                listener.onPlaybackStateChanged(state)
            }
            playerStateChanged = true
        }
        if (playWhenReady != getPlayWhenReady()) {
            this.currentPlayWhenReady = playWhenReady
            setBecomingNoisyRegistered(playWhenReady)
            listeners.queueEvent(EVENT_PLAY_WHEN_READY_CHANGED) { listener ->
                listener.onPlayWhenReadyChanged(playWhenReady, playWhenReadyChangeReason)
            }
            playerStateChanged = true
        }
        if (playerStateChanged) {
            // The deprecated combined callback, as ExoPlayer sends it. This used to be a second
            // onPlaybackStateChanged, so every state change arrived twice (ENDED too).
            listeners.queueEvent(C.INDEX_UNSET) { listener ->
                @Suppress("DEPRECATION") listener.onPlayerStateChanged(playWhenReady, state)
            }
        }
        if (wasPlaying != isPlaying) {
            listeners.queueEvent(EVENT_IS_PLAYING_CHANGED) { listener ->
                listener.onIsPlayingChanged(isPlaying)
            }
        }
        listeners.flushEvents()
    }

    /**
     * Select a Track or disable a [MPVTrackType] in the current player.
     *
     * @param trackType The [MPVTrackType]
     * @param id Id to select or [C.INDEX_UNSET] to disable [MPVTrackType]
     * @return true if the track is or was already selected
     */
    private fun selectTrack(trackType: MPVTrackType, id: String) {
        // An explicit audio selection command can change the decoded/encoded output.
        // Revoke experimental offset ownership before sending it, even for "auto".
        if (trackType == MPVTrackType.AUDIO) resetAudioDelayPreview()
        mpv.setPropertyString(trackType.type, id)
    }

    /**
     * CE (#711): selects subtitle track [id] for the player: a file mpv does not have yet is
     * fetched, shown once mpv has it, and listed as selected meanwhile.
     */
    private fun selectSubtitle(id: String) {
        subtitles.select(id)?.let { selectTrack(MPVTrackType.SUBTITLE, it) }
        fetchSubtitleFiles()
        publishSubtitleTrackChanges()
    }

    /** Rebuild the published tracks when subtitle state changes without a native track-list event. */
    private fun publishSubtitleTrackChanges() {
        val trackList = lastTrackList ?: return
        val newTracks = getTracks(trackList, subtitles)
        if (newTracks == currentTracks) return
        currentTracks = newTracks
        listeners.sendEvent(EVENT_TRACKS_CHANGED) { listener ->
            listener.onTracksChanged(currentTracks)
        }
    }

    /** CE (#711): starts the downloads of the subtitle files that are wanted and not there. */
    private fun fetchSubtitleFiles() {
        for (url in subtitles.toFetch()) {
            val request = admitSubtitleRequest(url, subtitles)
            if (request == null) {
                Timber.w("Subtitle file download rejected: invalid HTTP URL")
                publishSubtitleTrackChanges()
                continue
            }
            val name = subtitleFileName(url)
            val target = File(subtitleDir, "${subtitleDownloadCount++}-$name")
            Timber.d("Subtitle file downloading: $name")
            val call = subtitleHttpClient.newCall(request)
            subtitleDownloads[url] = call
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        post { onSubtitleDownloadFailed(url, call, e, retriable = true) }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                if (!it.isSuccessful) {
                                    // The server turned it down for good: no retries (as on
                                    // ExoPlayer, SubtitleFileMediaPeriod.isRetriable).
                                    val retriable = it.code !in 400..499
                                    val error = IOException("HTTP ${it.code}")
                                    post { onSubtitleDownloadFailed(url, call, error, retriable) }
                                    return
                                }
                                val body = it.body ?: throw IOException("No body")
                                subtitleCache.write(target, body.byteStream())
                            }
                            post { onSubtitleDownloaded(url, target) }
                        } catch (e: IOException) {
                            target.delete()
                            post { onSubtitleDownloadFailed(url, call, e, retriable = true) }
                        }
                    }
                },
            )
        }
    }

    private fun onSubtitleDownloaded(url: String, target: File) {
        subtitleDownloads.remove(url)
        val name = subtitleFileName(url)
        if (!subtitles.isFileOfItem(url)) {
            // The item it was for is gone (its download ended as the next one started).
            Thread { target.delete() }.start()
            subtitles.downloadCanceled(url)
            return
        }
        Timber.d("Subtitle file downloaded: $name")
        subtitles.downloaded(url, target.path)
        addSubtitleFiles()
    }

    private fun onSubtitleDownloadFailed(
        url: String,
        call: Call,
        error: IOException,
        retriable: Boolean,
    ) {
        subtitleDownloads.remove(url)
        val name = subtitleFileName(url)
        if (call.isCanceled()) {
            Timber.d("Subtitle file download canceled: $name")
            subtitles.downloadCanceled(url)
            // The same item may have been reopened before this cancellation was delivered.
            // Re-evaluate the current wanted file after clearing the in-flight admission.
            fetchSubtitleFiles()
            return
        }
        Timber.w("Subtitle file download failed: $name: ${error.javaClass.simpleName}")
        if (subtitles.downloadFailed(url, retriable)) {
            handler.postDelayed({ if (!released) fetchSubtitleFiles() }, SUBTITLE_RETRY_DELAY_MS)
        }
        // A terminal download failure can clear the pending selection without a native event.
        publishSubtitleTrackChanges()
    }

    /**
     * CE (#711): stops the subtitle downloads that are not for the current item's files and deletes
     * the files of the item before, so they do not pile up over a queue.
     */
    private fun dropOtherSubtitleFiles() {
        val calls = subtitleDownloads.filterKeys { !subtitles.isFileOfItem(it) }
        if (calls.isNotEmpty()) Timber.d("Subtitle file downloads canceled: ${calls.size}")
        calls.values.forEach { it.cancel() }
        val stale = subtitles.dropOtherDownloads()
        if (stale.isNotEmpty()) Thread { stale.forEach { File(it).delete() } }.start()
    }

    /**
     * CE (#853): the files added to items while they played ([addSubtitleFile]), by media id. They
     * stay for the player's life, so the item loaded again (after an error, or back to it with
     * Previous) still has them, also when its media item does not.
     */
    private val addedSubtitleFiles = HashMap<String, MutableList<MpvSubtitleFiles.SubtitleFile>>()

    /**
     * CE (#853): adds [subtitle], a local file, to the item that plays, without loading it again. A
     * reload of the same file and position (setMediaItems with the same item, then prepare) reached
     * READY with the duration and seekability unknown: the controls showed 00:00 and no seek
     * buttons, and the new file's track was not selected.
     */
    fun addSubtitleFile(subtitle: MediaItem.SubtitleConfiguration) {
        val mediaId = currentMediaItem?.mediaId ?: return
        val file = subtitle.toSubtitleFile()
        val added = addedSubtitleFiles.getOrPut(mediaId) { mutableListOf() }
        if (added.none { it.url == file.url }) added += file
        subtitles.add(file)
        // Before the file starts, START_FILE adds it with the others.
        addSubtitleFiles()
        val trackList = lastTrackList ?: return
        currentTracks = getTracks(trackList, subtitles)
        listeners.sendEvent(EVENT_TRACKS_CHANGED) { listener ->
            listener.onTracksChanged(currentTracks)
        }
    }

    /** [files] of the item [mediaId], then those added to it while it played that it lacks. */
    private fun withAddedSubtitleFiles(
        mediaId: String,
        files: List<MpvSubtitleFiles.SubtitleFile>,
    ): List<MpvSubtitleFiles.SubtitleFile> =
        files +
            addedSubtitleFiles[mediaId].orEmpty().filter { added ->
                files.none { it.url == added.url }
            }

    private fun MediaItem.SubtitleConfiguration.toSubtitleFile() =
        MpvSubtitleFiles.SubtitleFile(
            url = "$uri",
            // CE (#597): a subtitle without a title has none, not the title "null".
            title = label.orEmpty(),
            language = language.orEmpty(),
            mimeType = mimeType,
            forced = selectionFlags and C.SELECTION_FLAG_FORCED != 0,
            default = selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
        )

    /** CE (#711): gives mpv the subtitle files that are there and that it does not have. */
    private fun addSubtitleFiles() {
        if (!fileStarted) return
        for ((index, path) in subtitles.takeToAdd()) {
            val file = subtitles.files[index]
            mpv.command(
                arrayOf(
                    // CE (#617): returns at once; mpv reads the file on its own thread.
                    /* prefix= */ "async",
                    /* command= */ "sub-add",
                    /* url= */ path,
                    /* flags= */ "auto",
                    /* title= */ file.title,
                    /* lang= */ file.language,
                ),
            )
        }
    }

    // Timeline wrapper
    private val timeline: Timeline =
        object : Timeline() {
            /** Returns the number of windows in the timeline. */
            override fun getWindowCount(): Int {
                return internalMediaItems.size
            }

            /**
             * Populates a [Timeline.Window] with data for the window at the specified index.
             *
             * @param windowIndex The index of the window.
             * @param window The [Timeline.Window] to populate. Must not be null.
             * @param defaultPositionProjectionUs A duration into the future that the populated
             *   window's default start position should be projected.
             * @return The populated [Timeline.Window], for convenience.
             */
            override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long,
            ): Window {
                val currentMediaItem =
                    internalMediaItems.getOrNull(windowIndex) ?: MediaItem.Builder().build()
                return window.set(
                    /* uid = */ windowIndex,
                    /* mediaItem = */ currentMediaItem,
                    /* manifest = */ null,
                    /* presentationStartTimeMs = */ C.TIME_UNSET,
                    /* windowStartTimeMs = */ C.TIME_UNSET,
                    /* elapsedRealtimeEpochOffsetMs = */ C.TIME_UNSET,
                    /* isSeekable = */ isSeekable,
                    /* isDynamic = */ false,
                    // Not the item's liveConfiguration: it is never null (UNSET by default), and a
                    // non-null one makes the window live, so the media session hid the position.
                    /* liveConfiguration = */ null,
                    /* defaultPositionUs = */ 0,
                    /* durationUs = */ Util.msToUs(currentDurationMs ?: C.TIME_UNSET),
                    /* firstPeriodIndex = */ windowIndex,
                    /* lastPeriodIndex = */ windowIndex,
                    /* positionInFirstPeriodUs = */ 0,
                )
            }

            /** Returns the number of periods in the timeline. */
            override fun getPeriodCount(): Int {
                return internalMediaItems.size
            }

            /**
             * Populates a [Timeline.Period] with data for the period at the specified index.
             *
             * @param periodIndex The index of the period.
             * @param period The [Timeline.Period] to populate. Must not be null.
             * @param setIds Whether [Timeline.Period.id] and [Timeline.Period.uid] should be
             *   populated. If false, the fields will be set to null. The caller should pass false
             *   for efficiency reasons unless the fields are required.
             * @return The populated [Timeline.Period], for convenience.
             */
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                return period.set(
                    periodIndex,
                    periodIndex,
                    periodIndex,
                    Util.msToUs(currentDurationMs ?: C.TIME_UNSET),
                    0,
                    AdPlaybackState.NONE,
                    false,
                )
            }

            /**
             * Returns the index of the period identified by its unique [Timeline.Period.uid], or
             * [ ][C.INDEX_UNSET] if the period is not in the timeline.
             *
             * @param uid A unique identifier for a period.
             * @return The index of the period, or [C.INDEX_UNSET] if the period was not found.
             */
            override fun getIndexOfPeriod(uid: Any): Int {
                return uid as Int
            }

            /**
             * Returns the unique id of the period identified by its index in the timeline.
             *
             * @param periodIndex The index of the period.
             * @return The unique id of the period.
             */
            override fun getUidOfPeriod(periodIndex: Int): Any {
                return periodIndex
            }
        }

    // OnAudioFocusChangeListener implementation.

    /**
     * Called on the listener to notify it the audio focus for this listener has been changed. The
     * focusChange value indicates whether the focus was gained, whether the focus was lost, and
     * whether that loss is transient, or whether the new focus holder will hold it for an unknown
     * amount of time. When losing focus, listeners can use the focus change information to decide
     * what behavior to adopt when losing focus. A music player could for instance elect to lower
     * the volume of its music stream (duck) for transient focus losses, and pause otherwise.
     *
     * @param focusChange the type of focus change, one of [AudioManager.AUDIOFOCUS_GAIN],
     *   [AudioManager.AUDIOFOCUS_LOSS], [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] and
     *   [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK].
     */
    override fun onAudioFocusChange(focusChange: Int) {
        if (released || !handleAudioFocus) return
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                mpv.setPropertyBoolean("pause", true)
                clearAudioFocusInterruption()
                setPlayerStateAndNotifyIfChanged(
                    playWhenReady = false,
                    playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                    suppression = PLAYBACK_SUPPRESSION_REASON_NONE,
                )
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (audioFocusInterruption.suspendPlayback()) {
                    mpv.setPropertyBoolean("pause", true)
                    setPlayerStateAndNotifyIfChanged(
                        suppression = PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
                    )
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (audioFocusInterruption.duck()) {
                    mpv.command(arrayOf("multiply", "volume", "$AUDIO_FOCUS_DUCKING"))
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val interrupted = clearAudioFocusInterruption()
                if (interrupted && playWhenReady && isPlayerReady && playerError == null) {
                    mpv.setPropertyBoolean("pause", false)
                }
                // Queue the native action before notifying reentrant listeners; an explicit
                // Pause issued by a listener must win over this gain.
                setPlayerStateAndNotifyIfChanged(suppression = PLAYBACK_SUPPRESSION_REASON_NONE)
            }
        }
    }

    private fun clearAudioFocusInterruption(): Boolean {
        val previous = audioFocusInterruption.clear()
        if (previous.ducked) {
            mpv.command(arrayOf("multiply", "volume", "${1f / AUDIO_FOCUS_DUCKING}"))
        }
        return previous.suspended
    }

    // Player implementation.

    /**
     * Returns the [Looper] associated with the application thread that's used to access the player
     * and on which player events are received.
     */
    override fun getApplicationLooper(): Looper {
        return handler.looper
    }

    /**
     * Registers a listener to receive all events from the player.
     *
     * @param listener The listener to register.
     */
    override fun addListener(listener: Player.Listener) {
        listeners.add(listener)
        videoListeners.add(listener)
    }

    /**
     * Unregister a listener registered through [.addListener]. The listener will no longer receive
     * events.
     *
     * @param listener The listener to unregister.
     */
    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        videoListeners.remove(listener)
    }

    /**
     * Clears the playlist and adds the specified [MediaItems][MediaItem].
     *
     * @param mediaItems The new [MediaItems][MediaItem].
     * @param resetPosition Whether the playback position should be reset to the default position in
     *   the first [Timeline.Window]. If false, playback will start from the position defined by
     *   [.getCurrentWindowIndex] and [.getCurrentPosition].
     */
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        startNewLoad(index = null)
        errorRecovery.forget()
        reloadingAfterError = false
        // CE (#723): in one step, see clearPlaylistCommand.
        mpv.command(clearPlaylistCommand())
        // A copy: callers pass immutable lists (listOf, Guava), and addMediaItems adds to it.
        internalMediaItems = mediaItems.toMutableList()
        startPositions.clear()
    }

    /**
     * Clears the playlist and adds the specified [MediaItems][MediaItem].
     *
     * @param mediaItems The new [MediaItems][MediaItem].
     * @param startWindowIndex The window index to start playback from. If [C.INDEX_UNSET] is
     *   passed, the current position is not reset.
     * @param startPositionMs The position in milliseconds to start playback from. If
     *   [ ][C.TIME_UNSET] is passed, the default position of the given window is used. In any case,
     *   if `startWindowIndex` is set to [C.INDEX_UNSET], this parameter is ignored and the position
     *   is not reset at all.
     * @throws androidx.media3.common.IllegalSeekPositionException If the provided
     *   `startWindowIndex` is not within the bounds of the list of media items.
     */
    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startWindowIndex: Int,
        startPositionMs: Long,
    ) {
        startNewLoad(index = null)
        errorRecovery.forget()
        reloadingAfterError = false
        // CE (#723): in one step, see clearPlaylistCommand.
        mpv.command(clearPlaylistCommand())
        // A copy: callers pass immutable lists (listOf, Guava), and addMediaItems adds to it.
        internalMediaItems = mediaItems.toMutableList()
        startPositions.clear()
        // CE (#723): the index the new playlist starts at, as ExoPlayer reports it. prepare() has
        // mpv play that entry without starting another one first, so it holds until the item
        // changes. It was 0 until mpv reported the index, which named the first item meanwhile.
        val startIndex = if (startWindowIndex in mediaItems.indices) startWindowIndex else 0
        currentMediaItemIndex = startIndex
        initialIndex = startIndex
        initialSeekTo = startPositionMs
        // Before prepare() sends a state change: the media session checks its cached position
        // against the timeline then, and crashed on a shorter playlist (#453).
        itemTransitions.playlistReplaced(timeline, internalMediaItems, startWindowIndex)
        listeners.flushEvents()
    }

    /**
     * Adds a list of media items at the given index of the playlist.
     *
     * @param index The index at which to add the media items. If the index is larger than the size
     *   of the playlist, the media items are added to the end of the playlist.
     * @param mediaItems The [MediaItems][MediaItem] to add.
     */
    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {
        // BasePlayer.addMediaItem(item) passes Int.MAX_VALUE for "at the end".
        val insertAt = index.coerceIn(0, internalMediaItems.size)
        internalMediaItems.addAll(insertAt, mediaItems)
        mediaItems.forEachIndexed { offset, mediaItem ->
            mpv.command(
                arrayOf(
                    "loadfile",
                    "${mediaItem.localConfiguration?.uri}",
                    "insert-at",
                    (insertAt + offset).toString(),
                ),
            )
        }
        // mpv's playlist-current-pos follows, but the index is needed right away by callers.
        if (insertAt <= currentMediaItemIndex && internalMediaItems.size > mediaItems.size) {
            currentMediaItemIndex += mediaItems.size
        }
    }

    /**
     * Moves the media item range to the new index.
     *
     * @param fromIndex The start of the range to move.
     * @param toIndex The first item not to be included in the range (exclusive).
     * @param newIndex The new index of the first media item of the range. If the new index is
     *   larger than the size of the remaining playlist after removing the range, the range is moved
     *   to the end of the playlist.
     */
    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
        // Not supported. COMMAND_CHANGE_MEDIA_ITEMS is not advertised, so no controller calls it.
        Timber.w("MPVPlayer does not support moveMediaItems")
    }

    override fun replaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: MutableList<MediaItem>,
    ) {
        // Not supported, as moveMediaItems.
        Timber.w("MPVPlayer does not support replaceMediaItems")
    }

    /**
     * Removes a range of media items from the playlist.
     *
     * @param fromIndex The index at which to start removing media items.
     * @param toIndex The index of the first item to be kept (exclusive). If the index is larger
     *   than the size of the playlist, media items to the end of the playlist are removed.
     */
    override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
        // clearMediaItems() passes Int.MAX_VALUE.
        val end = toIndex.coerceAtMost(internalMediaItems.size)
        if (fromIndex < 0 || fromIndex >= end) return
        val removesCurrent = currentMediaItemIndex in fromIndex until end
        if (removesCurrent) {
            if (seekCompletion.hasRetryTarget) errorRecovery.forget()
            startNewLoad(index = null)
        }
        // From the end, so the indexes of the entries still to remove don't move.
        for (index in end - 1 downTo fromIndex) {
            startPositions.forget(internalMediaItems[index])
            mpv.command(arrayOf("playlist-remove", "$index"))
        }
        internalMediaItems.subList(fromIndex, end).clear()
        when {
            internalMediaItems.isEmpty() -> {
                currentMediaItemIndex = 0
                setPlayerStateAndNotifyIfChanged(playbackState = STATE_ENDED)
            }
            // mpv plays the entry after the removed one, or stops after the last one.
            removesCurrent -> {
                currentMediaItemIndex = fromIndex.coerceAtMost(internalMediaItems.size - 1)
                if (fromIndex < internalMediaItems.size) {
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                } else {
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_ENDED)
                }
            }
            currentMediaItemIndex >= end -> currentMediaItemIndex -= end - fromIndex
        }
    }

    /**
     * Returns the player's currently available [Commands].
     *
     * The returned [Commands] are not updated when available commands change. Use
     * [ ][Player.Listener.onAvailableCommandsChanged] to get an update when the available commands
     * change.
     *
     * Executing a command that is not available (for example, calling [.next] if
     * [ ][.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM] is unavailable) will neither throw an exception nor
     * generate a [.getPlayerError] player error}.
     *
     * [.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM] and [.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM] are unavailable
     * if there is no such [MediaItem].
     *
     * @return The currently available [Commands].
     * @see Player.Listener.onAvailableCommandsChanged
     */
    override fun getAvailableCommands(): Commands {
        return Commands.Builder()
            .addAll(permanentAvailableCommands)
            .addIf(COMMAND_SEEK_TO_DEFAULT_POSITION, !isPlayingAd)
            .addIf(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, isCurrentMediaItemSeekable && !isPlayingAd)
            .addIf(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, hasPreviousMediaItem() && !isPlayingAd)
            .addIf(
                COMMAND_SEEK_TO_PREVIOUS,
                !currentTimeline.isEmpty &&
                    (hasPreviousMediaItem() ||
                        !isCurrentMediaItemLive ||
                        isCurrentMediaItemSeekable) &&
                    !isPlayingAd,
            )
            .addIf(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, hasNextMediaItem() && !isPlayingAd)
            .addIf(
                COMMAND_SEEK_TO_NEXT,
                !currentTimeline.isEmpty &&
                    (hasNextMediaItem() || (isCurrentMediaItemLive && isCurrentMediaItemDynamic)) &&
                    !isPlayingAd,
            )
            .addIf(COMMAND_SEEK_TO_MEDIA_ITEM, !isPlayingAd)
            .addIf(COMMAND_SEEK_BACK, isCurrentMediaItemSeekable && !isPlayingAd)
            .addIf(COMMAND_SEEK_FORWARD, isCurrentMediaItemSeekable && !isPlayingAd)
            .build()
    }

    /**
     * Sends [Player.Listener.onAvailableCommandsChanged] when [getAvailableCommands] differs from
     * what was last sent. The media session caches the commands it shows to controllers (the
     * notification's buttons) and only refreshes them on this event.
     */
    private fun notifyAvailableCommandsIfChanged() {
        val commands = availableCommands
        if (commands == notifiedAvailableCommands) return
        notifiedAvailableCommands = commands
        listeners.sendEvent(EVENT_AVAILABLE_COMMANDS_CHANGED) { listener ->
            listener.onAvailableCommandsChanged(commands)
        }
    }

    /**
     * Forgets what belongs to the previous file. Not the playback state or playWhenReady: callers
     * change those through [setPlayerStateAndNotifyIfChanged], so listeners hear about it. Clearing
     * them here silently left playWhenReady false after every prepare (#305).
     */
    private fun resetInternalState() {
        engineChangeLoadEpoch++
        isPlayerReady = false
        clearStall()
        fileTimeline.reset()
        currentPositionMs = null
        currentCacheDurationMs = null
        currentTracks = Tracks.EMPTY
        // Speed is a session property, not a file property; mpv keeps it across loads.
        subtitles.reset(emptyList(), preferredLanguage = null)
        fileStarted = false
        lastTrackList = null
        mpv.setPropertyDouble("sub-delay", 0.0)
    }

    /** Prepares the player. */
    override fun prepare() {
        clearPlayerError()
        // #474: after an error, load the item it was on again instead of the whole playlist.
        val standardIndex = errorRecovery.onPrepare(internalMediaItems.size)
        seekCompletion.retryIndex(internalMediaItems, standardIndex)?.let { index ->
            reloadAfterError(index)
            return
        }
        startNewLoad(index = null)
        startPositions.clear()
        // The start option for the first item only, as before: a later one seeks once it is up.
        val startSeconds =
            if (initialIndex == 0 && initialSeekTo > 0L) {
                internalMediaItems.getOrNull(initialIndex)?.let {
                    startPositions.remember(it, initialSeekTo)
                }
                initialSeekTo.toDouble().div(C.MILLIS_PER_SECOND)
            } else {
                null
            }
        val uris = internalMediaItems.map { "${it.localConfiguration?.uri}" }
        playlistLoadCommands(uris, initialIndex, startSeconds).forEach { mpv.command(it) }
        // CE (#723): the loaded playlist plays nothing yet, so this always sends the
        // playlist-play-index, also when currentMediaItemIndex is initialIndex already.
        prepareMediaItem(initialIndex, play = true)
    }

    /**
     * #576: this player loads something or stops, at playlist entry [index] when it names one. Ends
     * the failure of the file before it ([MpvLoadState]) and drops a report that was still held.
     */
    private fun startNewLoad(index: Int?) {
        engineChangeLoadEpoch++
        resetAudioDelayPreview()
        clearSeekCompletion()
        seekCompletion.newLoad()
        loadState.newLoad(index)
        itemLeftPosition.clear()
        handler.removeCallbacks(loadErrorHoldTimeout)
    }

    private fun clearSeekCompletion() {
        seekCompletion.clear()
        handler.removeCallbacks(seekCompletionTimeout)
    }

    private fun clearPlayerError() {
        if (playerError == null) return
        playerError = null
        listeners.sendEvent(EVENT_PLAYER_ERROR) { listener -> listener.onPlayerErrorChanged(null) }
    }

    /**
     * #474: loads the item at [index], which an error stopped, again at the position playback got
     * to, as ExoPlayer does on prepare() after an error. The new entry goes in before the old one
     * and plays, then the old one is removed: the item keeps its index, so no item transition is
     * sent (#453), and mpv opens it at the position instead of seeking there.
     */
    private fun reloadAfterError(index: Int) {
        val positionMs = seekCompletion.retryPositionMs(currentPosition)
        val uri = "${internalMediaItems[index].localConfiguration?.uri}"
        Timber.d("mpv: loading item $index again at $positionMs ms after the error")
        // The same index, so this sends no playlist-play-index: it resets only file state.
        prepareMediaItem(index)
        initialSeekTo = positionMs
        // #576: no start option at 0, as in prepare(): an item that never opened is loaded again
        // from its beginning, and mpv seeks for start=0 too.
        startPositions.remember(internalMediaItems[index], positionMs)
        val startSeconds = positionMs.toDouble().div(C.MILLIS_PER_SECOND)
        // The start option belongs to the new entry. insert-at-play would only play it when mpv
        // plays nothing, and after a stream break it still holds the old file.
        reloadingAfterError = true
        if (positionMs > 0L) {
            mpv.command(arrayOf("loadfile", uri, "insert-at", "$index", "start=$startSeconds"))
        } else {
            mpv.command(arrayOf("loadfile", uri, "insert-at", "$index"))
        }
        mpv.command(arrayOf("playlist-play-index", "$index"))
        mpv.command(arrayOf("playlist-remove", "${index + 1}"))
    }

    /**
     * Returns the current [playback state][Player.State] of the player.
     *
     * @return The current [playback state][Player.State].
     * @see Player.Listener.onPlaybackStateChanged
     */
    override fun getPlaybackState(): Int {
        return playbackState
    }

    /**
     * Returns the reason why playback is suppressed even though [.getPlayWhenReady] is `true`, or
     * [.PLAYBACK_SUPPRESSION_REASON_NONE] if playback is not suppressed.
     *
     * @return The current [playback suppression reason][Player.PlaybackSuppressionReason].
     * @see Player.Listener.onPlaybackSuppressionReasonChanged
     */
    override fun getPlaybackSuppressionReason(): Int {
        return suppressionReason
    }


    /**
     * Returns the error that caused playback to fail. This is the same error that will have been
     * reported via [Player.Listener.onPlayerError] at the time of failure. It can be queried using
     * this method until the player is re-prepared.
     *
     * Note that this method will always return `null` if [.getPlaybackState] is not [.STATE_IDLE].
     *
     * @return The error, or `null`.
     * @see Player.Listener.onPlayerError
     */
    override fun getPlayerError(): PlaybackException? {
        return playerError
    }

    /**
     * Sets whether playback should proceed when [.getPlaybackState] == [.STATE_READY].
     *
     * If the player is already in the ready state then this method pauses and resumes playback.
     *
     * @param playWhenReady Whether playback should proceed when ready.
     */
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        // Resolve focus before publishing play intent, including Play before the first frame.
        // Native pause/unpause is queued before listener notification so reentrant Pause wins.
        applyMpvPlayRequest(
            released = released,
            current = currentPlayWhenReady,
            requested = playWhenReady,
            ready = isPlayerReady && playerError == null,
            requestFocus = {
                if (!handleAudioFocus) true else {
                    val result = AudioManagerCompat.requestAudioFocus(audioManager, audioFocusRequest)
                    if (stagingSurface != null) Timber.tag("EngineStage").d("Explicit play audio focus result=%d", result)
                    val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    if (granted) clearAudioFocusInterruption()
                    granted
                }
            },
            setPaused = { mpv.setPropertyBoolean("pause", it) },
            publish = { accepted ->
                setPlayerStateAndNotifyIfChanged(
                    playWhenReady = accepted,
                    playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                    suppression = if (accepted && handleAudioFocus) PLAYBACK_SUPPRESSION_REASON_NONE
                        else suppressionReason,
                )
            },
        )
    }

    /**
     * Whether playback will proceed when [.getPlaybackState] == [.STATE_READY].
     *
     * @return Whether playback will proceed when ready.
     * @see Player.Listener.onPlayWhenReadyChanged
     */
    override fun getPlayWhenReady(): Boolean {
        return currentPlayWhenReady
    }

    /**
     * Sets the [Player.RepeatMode] to be used for playback.
     *
     * @param repeatMode The repeat mode.
     */
    override fun setRepeatMode(repeatMode: Int) {
        // CE (#1074, Upstream: 5365d05b7): keep the mode, so getRepeatMode() reports it.
        val changed = this.repeatMode != repeatMode
        this.repeatMode = repeatMode
        when (repeatMode) {
            REPEAT_MODE_OFF -> {
                mpv.setOptionString("loop-file", "no")
                mpv.setOptionString("loop-playlist", "no")
            }
            REPEAT_MODE_ONE -> {
                mpv.setOptionString("loop-file", "inf")
                mpv.setOptionString("loop-playlist", "no")
            }
            REPEAT_MODE_ALL -> {
                mpv.setOptionString("loop-file", "no")
                mpv.setOptionString("loop-playlist", "inf")
            }
        }
        if (changed) {
            listeners.sendEvent(EVENT_REPEAT_MODE_CHANGED) { listener ->
                listener.onRepeatModeChanged(repeatMode)
            }
            // Repeat all makes the last item's Next available: the media session only hears it
            // here.
            notifyAvailableCommandsIfChanged()
        }
    }

    /**
     * Returns the current [Player.RepeatMode] used for playback.
     *
     * @return The current repeat mode.
     * @see Player.Listener.onRepeatModeChanged
     */
    override fun getRepeatMode(): Int {
        return repeatMode
    }

    /**
     * Sets whether shuffling of windows is enabled.
     *
     * @param shuffleModeEnabled Whether shuffling is enabled.
     */
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        // Not supported; COMMAND_SET_SHUFFLE_MODE is not advertised.
        Timber.w("MPVPlayer does not support shuffle")
    }

    /**
     * Returns whether shuffling of windows is enabled.
     *
     * @see Player.Listener.onShuffleModeEnabledChanged
     */
    override fun getShuffleModeEnabled(): Boolean {
        return false
    }

    /**
     * Whether the player is currently loading the source.
     *
     * @return Whether the player is currently loading the source.
     * @see Player.Listener.onIsLoadingChanged
     */
    override fun isLoading(): Boolean {
        return false
    }

    /**
     * Seeks to a position specified in milliseconds in the specified window.
     *
     * @param mediaItemIndex The index of the window.
     * @param positionMs The seek position in the specified window, or [C.TIME_UNSET] to seek to the
     *   window's default position.
     * @param seekCommand The {@link Player.Command} used to trigger the seek.
     * @param isRepeatingCurrentItem Whether this seeks repeats the current item.
     * @throws androidx.media3.common.IllegalSeekPositionException If the player has a non-empty
     *   timeline and the provided `windowIndex` is not within the bounds of the current timeline.
     */
    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
        @Player.Command seekCommand: Int,
        isRepeatingCurrentItem: Boolean,
    ) {
        val oldPosition = currentPositionInfo()
        if (playerError != null) {
            if (mediaItemIndex == currentMediaItemIndex) {
                // #474: mpv holds the broken file; prepare() loads it again from here.
                val seekTo = if (positionMs != C.TIME_UNSET) positionMs else 0L
                seekCompletion.overrideRetryPosition(seekTo)
                currentPositionMs = seekTo
                initialSeekTo = seekTo
                notifyPositionDiscontinuity(
                    oldPosition,
                    positionInfo(mediaItemIndex, seekTo),
                    DISCONTINUITY_REASON_SEEK,
                )
                return
            }
            // Another item is a new load, as after setMediaItems.
            clearPlayerError()
            errorRecovery.forget()
        }
        if (mediaItemIndex == currentMediaItemIndex) {
            val seekTo = if (positionMs != C.TIME_UNSET) positionMs else initialSeekTo
            if (seekCompletion.supersede(SystemClock.elapsedRealtime(), seekTo)) {
                handler.removeCallbacks(seekCompletionTimeout)
                handler.postDelayed(seekCompletionTimeout, MpvStallWatch.GIVE_UP_MS)
            }
            initialSeekTo = seekTo
            applyInitialSeek()
            notifyPositionDiscontinuity(
                oldPosition,
                positionInfo(mediaItemIndex, seekTo),
                DISCONTINUITY_REASON_SEEK,
            )
        } else {
            initialSeekTo =
                pendingSeekOnItemChange(
                    initialSeekTo,
                    positionMs.takeUnless { it == C.TIME_UNSET },
                    mediaItemIndex in internalMediaItems.indices,
                )
            prepareMediaItem(mediaItemIndex)
            // prepareMediaItem is a no-op for an index outside the playlist; nothing moved then.
            if (internalMediaItems.getOrNull(mediaItemIndex) != null) {
                notifyPositionDiscontinuity(
                    oldPosition,
                    positionInfo(mediaItemIndex, initialSeekTo),
                    DISCONTINUITY_REASON_SEEK,
                )
            }
            // #1121: playWhenReady stays as it was, as on ExoPlayer: a move while paused stays
            // paused. The new file applies it when it is ready; an auto-advance plays itself.
        }
    }

    /**
     * Issues the pending [initialSeekTo] to mpv once the current file is ready; until then it stays
     * pending and is applied from MPV_EVENT_PLAYBACK_RESTART. Does not notify listeners — callers
     * that represent an actual seek report the discontinuity themselves.
     *
     * @return Whether a seek was issued.
     */
    private fun applyInitialSeek(): Boolean {
        if (!isPlayerReady) return false
        // #1116: until mpv reports the seek, the position that stood still is stale; it must not
        // count as standing at the end.
        stallWatch.reset()
        mpv.command(
            arrayOf("seek", "${initialSeekTo.toDouble().div(C.MILLIS_PER_SECOND)}", "absolute"),
        )
        streamBreak.onSeek(initialSeekTo)
        initialSeekTo = 0L
        return true
    }

    private fun currentPositionInfo(): Player.PositionInfo =
        positionInfo(currentMediaItemIndex, currentPositionMs ?: 0L)

    private fun positionInfo(mediaItemIndex: Int, positionMs: Long): Player.PositionInfo =
        Player.PositionInfo(
            /* windowUid= */ mediaItemIndex,
            /* mediaItemIndex= */ mediaItemIndex,
            /* mediaItem= */ internalMediaItems.getOrNull(mediaItemIndex),
            /* periodUid= */ mediaItemIndex,
            /* periodIndex= */ mediaItemIndex,
            /* positionMs= */ positionMs,
            /* contentPositionMs= */ positionMs,
            /* adGroupIndex= */ C.INDEX_UNSET,
            /* adIndexInAdGroup= */ C.INDEX_UNSET,
        )

    /**
     * Notifies listeners of a position discontinuity through both [Player.Listener] overloads. In
     * media3 these are independent default methods, so — like ExoPlayer — both must be invoked;
     * listeners may override either one.
     */
    private fun notifyPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        @Player.DiscontinuityReason reason: Int,
    ) {
        listeners.sendEvent(EVENT_POSITION_DISCONTINUITY) { listener ->
            @Suppress("DEPRECATION") listener.onPositionDiscontinuity(reason)
            listener.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }
    }

    /**
     * Resets the file state for the entry at [index] and, when [play], has mpv play it. Without
     * [play] only for another entry than the current one: playing the current one again restarts
     * it.
     */
    private fun prepareMediaItem(index: Int, play: Boolean = currentMediaItemIndex != index) {
        internalMediaItems.getOrNull(index)?.let { mediaItem ->
            // playlist-current-pos can arrive after the restart; use the item this load targets.
            loadingMediaItem = mediaItem
            // CE (#869): read before the reset forgets it; see MpvItemLeftPosition.
            val positionLeftMs =
                itemLeftPosition.positionMs(internalMediaItems.getOrNull(currentMediaItemIndex))
                    ?: currentPositionMs
            startNewLoad(index)
            resetInternalState()
            itemLeftPosition.onLoad(
                mediaItem,
                internalMediaItems.getOrNull(currentMediaItemIndex),
                positionLeftMs,
            )
            // CE (#711): the files are fetched when wanted, see MpvSubtitleFiles.
            subtitles.reset(
                withAddedSubtitleFiles(
                    mediaItem.mediaId,
                    mediaItem.localConfiguration?.subtitleConfigurations.orEmpty().map {
                        it.toSubtitleFile()
                    },
                ),
                preferredLanguage = trackSelectionParameters.preferredTextLanguages.firstOrNull(),
                // Subtitles off stay off: mpv had sid=no, so it showed none of the files.
                textOff = C.TRACK_TYPE_TEXT in trackSelectionParameters.disabledTrackTypes,
                // #1134: as mpv's alang, which picks the audio; #1215: the item's own language
                // with "Original language", which is no alang.
                audioLanguage =
                    mediaItem.startAudioLanguage()
                        ?: trackSelectionParameters.preferredAudioLanguages.firstOrNull(),
            )
            dropOtherSubtitleFiles()
            fetchSubtitleFiles()
            // Only set the playlist index when the index is not the currently playing item.
            // Otherwise
            // playback will be restarted.
            // This is a problem on initial load when the first item is still loading causing
            // duplicate
            // external subtitle entries.
            if (play) {
                mpv.command(arrayOf("playlist-play-index", "$index"))
            }
            setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
        }
    }

    override fun getSeekBackIncrement(): Long {
        return seekBackIncrement
    }

    override fun getSeekForwardIncrement(): Long {
        return seekForwardIncrement
    }

    override fun getMaxSeekToPreviousPosition(): Long {
        return C.DEFAULT_MAX_SEEK_TO_PREVIOUS_POSITION_MS
    }

    /**
     * Attempts to set the playback parameters. Passing [PlaybackParameters.DEFAULT] resets the
     * player to the default, which means there is no speed or pitch adjustment.
     *
     * Playback parameters changes may cause the player to buffer.
     * [ ][Player.Listener.onPlaybackParametersChanged] will be called whenever the currently active
     * playback parameters change.
     *
     * @param playbackParameters The playback parameters.
     */
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        // Observations arrive asynchronously. Always enqueue explicit requests, including a
        // return to the last observed speed while another request is still in flight.
        mpv.setPropertyDouble("speed", playbackParameters.speed.toDouble())
    }

    /**
     * Returns the currently active playback parameters.
     *
     * @see Player.Listener.onPlaybackParametersChanged
     */
    override fun getPlaybackParameters(): PlaybackParameters {
        return playbackParameters
    }

    override fun stop() {
        seekCompletion.stop(errorRecovery::forget)
        startNewLoad(index = null)
        mpv.command(arrayOf("stop", "keep-playlist"))
        // CE (#460): IDLE until prepare(), as ExoPlayer does. A stopped player that stayed READY
        // would look stalled to checkForStall and be loaded again by NetworkRecovery.
        isPlayerReady = false
        clearStall()
        setPlayerStateAndNotifyIfChanged(playbackState = STATE_IDLE)
    }

    /**
     * Releases the player. This method must be called when the player is no longer required. The
     * player must not be used after calling this method.
     */
    override fun release() {
        if (released) return
        resetAudioDelayPreview()
        clearSeekCompletion()
        applyFrameRateToSurface(currentSurface, 0f)
        // Detach while mpv still exists; surfaceDestroyed comes later and is a no-op then.
        if (currentSurface != null) detachVideoSurface()
        currentSurface = null
        boundSurfaceHolder?.removeCallback(surfaceHolder)
        boundSurfaceHolder = null
        if (handleAudioFocus) {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager, audioFocusRequest)
        }
        setBecomingNoisyRegistered(false)
        resetInternalState()
        // CE (#711): the subtitle downloads go with the player.
        if (subtitleDownloads.isNotEmpty()) {
            Timber.d("Subtitle file downloads canceled: ${subtitleDownloads.size}")
        }
        subtitleCache.retire()
        subtitleDownloads.values.forEach { it.cancel() }
        subtitleDownloads.clear()
        Thread {
            subtitleCache.cleanRetired()
            liveSubtitleDirs -= subtitleDir.name
        }
            .start()
        playbackState = STATE_IDLE
        currentPlayWhenReady = false
        mpvLib.removeObserver(this)
        mpvLib.removeLogObserver(logObserver)
        ffmpegLog?.remove(ffmpegLogSink)
        // Events mpv posted before removeObserver would otherwise still run, after destroy().
        handler.removeCallbacksAndMessages(null)
        listeners.release()
        released = true
        // #460: after the calls before it, and not on the main thread: destroy() waits for mpv's
        // core to quit, and a core stuck on a dead connection or a wedged decoder never does.
        val privateSurface = stagingSurface
        val privateTexture = stagingTexture
        stagingSurface = null
        stagingTexture = null
        calls.close {
            try {
                mpvLib.destroy()
            } finally {
                privateSurface?.release()
                privateTexture?.release()
            }
        }
    }

    private fun detachVideoSurface(): Boolean {
        // #460: deselect video first. With vo=null and video still selected, mpv re-creates the
        // hardware decoder in copy mode for a picture nobody sees; on the emulator's decoder that
        // new codec never answered, and every later libmpv call on the main thread waited on it.
        selectTrack(MPVTrackType.VIDEO, "no")
        Timber.d("Surface detached: vid=no, vo=null")
        mpv.setOptionString("vo", "null")
        mpv.setOptionString("force-window", "no")
        mpv.detachSurface()
        // The surface goes away when the caller returns, so wait for mpv to let go of it, but not
        // into an ANR when mpv's core is stuck. If it is, mpv detaches when it gets to it; until
        // then it renders into a surface that is gone, which fails without harm.
        val detached = calls.runBounded(SURFACE_DETACH_TIMEOUT_MS) {}
        if (!detached) Timber.w("mpv did not detach the surface within $SURFACE_DETACH_TIMEOUT_MS ms")
        return detached
    }

    override fun getCurrentTracks(): Tracks {
        return currentTracks
    }

    override fun getTrackSelectionParameters(): TrackSelectionParameters {
        return trackSelectionParameters
    }

    override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) {
        trackSelectionParameters = parameters

        // Disabled track types
        val disabledTrackTypes =
            parameters.disabledTrackTypes.map { MPVTrackType.fromMedia3TrackType(it) }

        // Overrides
        val notOverriddenTypes =
            mutableSetOf(MPVTrackType.VIDEO, MPVTrackType.AUDIO, MPVTrackType.SUBTITLE)
        // #460: without a surface, video stays deselected (see detachVideoSurface) until
        // surfaceCreated selects it from these parameters.
        if (currentSurface == null) notOverriddenTypes.remove(MPVTrackType.VIDEO)
        for (override in parameters.overrides) {
            val trackType = MPVTrackType.fromMedia3TrackType(override.key.type)
            notOverriddenTypes.remove(trackType)
            if (trackType == MPVTrackType.VIDEO && currentSurface == null) continue
            val id = override.key.getFormat(0).id ?: continue

            if (trackType == MPVTrackType.SUBTITLE) selectSubtitle(id)
            else selectTrack(trackType, id)
        }
        for (notOverriddenType in notOverriddenTypes) {
            val id = if (notOverriddenType in disabledTrackTypes) "no" else "auto"
            if (notOverriddenType == MPVTrackType.SUBTITLE) {
                selectSubtitle(id)
            } else {
                selectTrack(notOverriddenType, id)
            }
        }
    }

    /**
     * Returns the current combined [MediaMetadata], or [MediaMetadata.EMPTY] if not supported.
     *
     * This [MediaMetadata] is a combination of the [MediaItem.mediaMetadata] and the static and
     * dynamic metadata sourced from [Player.Listener.onMediaMetadataChanged].
     */
    override fun getMediaMetadata(): MediaMetadata {
        return currentMediaItem?.mediaMetadata ?: MediaMetadata.EMPTY
    }

    override fun getPlaylistMetadata(): MediaMetadata {
        return MediaMetadata.EMPTY
    }

    override fun setPlaylistMetadata(mediaMetadata: MediaMetadata) {
        // Not supported; COMMAND_SET_PLAYLIST_METADATA is not advertised.
        Timber.w("MPVPlayer does not support playlist metadata")
    }

    /**
     * Returns the current [Timeline]. Never null, but may be empty.
     *
     * @see Player.Listener.onTimelineChanged
     */
    override fun getCurrentTimeline(): Timeline {
        return timeline
    }

    /** Returns the index of the period currently being played. */
    override fun getCurrentPeriodIndex(): Int {
        return currentMediaItemIndex
    }

    override fun getCurrentMediaItemIndex(): Int {
        return currentMediaItemIndex
    }

    /**
     * Returns the duration of the current content window or ad in milliseconds, or
     * [ ][C.TIME_UNSET] if the duration is not known.
     */
    override fun getDuration(): Long {
        return timeline.getWindow(currentMediaItemIndex, window).durationMs
    }

    /**
     * Returns the playback position in the current content window or ad, in milliseconds, or the
     * prospective position in milliseconds if the [current timeline][.getCurrentTimeline] is empty.
     */
    override fun getCurrentPosition(): Long {
        // Before mpv's first time-pos, report the pending start position like ExoPlayer does,
        // never TIME_UNSET: the media session and the seek-by-offset methods use it as is.
        // CE (#869): the item still named while mpv moves to the next one keeps its position.
        return (itemLeftPosition.positionMs(internalMediaItems.getOrNull(currentMediaItemIndex))
                ?: currentPositionMs
                ?: initialSeekTo)
            .coerceAtLeast(0L)
    }

    /**
     * Returns an estimate of the position in the current content window or ad up to which data is
     * buffered, in milliseconds.
     */
    override fun getBufferedPosition(): Long {
        return currentCacheDurationMs ?: contentPosition
    }

    /**
     * Returns an estimate of the total buffered duration from the current position, in
     * milliseconds. This includes pre-buffered data for subsequent ads and windows.
     */
    override fun getTotalBufferedDuration(): Long {
        return bufferedDurationAheadMs(bufferedPosition, currentPosition)
    }

    /** Returns whether the player is currently playing an ad. */
    override fun isPlayingAd(): Boolean {
        return false
    }

    /**
     * If [.isPlayingAd] returns true, returns the index of the ad group in the period currently
     * being played. Returns [C.INDEX_UNSET] otherwise.
     */
    override fun getCurrentAdGroupIndex(): Int {
        return C.INDEX_UNSET
    }

    /**
     * If [.isPlayingAd] returns true, returns the index of the ad in its ad group. Returns
     * [C.INDEX_UNSET] otherwise.
     */
    override fun getCurrentAdIndexInAdGroup(): Int {
        return C.INDEX_UNSET
    }

    /**
     * If [.isPlayingAd] returns `true`, returns the content position that will be played once all
     * ads in the ad group have finished playing, in milliseconds. If there is no ad playing, the
     * returned position is the same as that returned by [.getCurrentPosition].
     */
    override fun getContentPosition(): Long {
        return currentPosition
    }

    /**
     * If [.isPlayingAd] returns `true`, returns an estimate of the content position in the current
     * content window up to which data is buffered, in milliseconds. If there is no ad playing, the
     * returned position is the same as that returned by [.getBufferedPosition].
     */
    override fun getContentBufferedPosition(): Long {
        return bufferedPosition
    }

    /** Returns the attributes for audio playback. */
    override fun getAudioAttributes(): AudioAttributes {
        return audioAttributes
    }

    /**
     * Sets the audio volume, with 0 being silence and 1 being unity gain (signal unchanged).
     *
     * @param audioVolume Linear output gain to apply to all audio channels.
     */
    override fun setVolume(audioVolume: Float) {
        // Not supported; COMMAND_SET_VOLUME is not advertised.
        Timber.w("MPVPlayer does not support setVolume")
    }

    /**
     * Returns the audio volume, with 0 being silence and 1 being unity gain (signal unchanged).
     *
     * @return The linear gain applied to all audio channels.
     */
    override fun getVolume(): Float {
        return mpv.getPropertyInt("volume")?.div(100f) ?: 0f
    }

    /**
     * Clears any [Surface], [SurfaceHolder], [SurfaceView] or [TextureView] currently set on the
     * player.
     */
    override fun clearVideoSurface() {
        // Only SurfaceView and SurfaceHolder are supported, see setVideoSurfaceHolder.
        Timber.w("MPVPlayer does not support clearVideoSurface")
    }

    /**
     * Clears the [Surface] onto which video is being rendered if it matches the one passed. Else
     * does nothing.
     *
     * @param surface The surface to clear.
     */
    override fun clearVideoSurface(surface: Surface?) {
        // Only SurfaceView and SurfaceHolder are supported, see setVideoSurfaceHolder.
        Timber.w("MPVPlayer does not support clearVideoSurface")
    }

    /**
     * Sets the [Surface] onto which video will be rendered. The caller is responsible for tracking
     * the lifecycle of the surface, and must clear the surface by calling `setVideoSurface(null)`
     * if the surface is destroyed.
     *
     * If the surface is held by a [SurfaceView], [TextureView] or [ ] then it's recommended to use
     * [.setVideoSurfaceView], [ ][.setVideoTextureView] or [.setVideoSurfaceHolder] rather than
     * this method, since passing the holder allows the player to track the lifecycle of the surface
     * automatically.
     *
     * @param surface The [Surface].
     */
    override fun setVideoSurface(surface: Surface?) {
        // Only SurfaceView and SurfaceHolder are supported, see setVideoSurfaceHolder.
        Timber.w("MPVPlayer does not support setVideoSurface, no video will show")
    }

    /**
     * Sets the [SurfaceHolder] that holds the [Surface] onto which video will be rendered. The
     * player will track the lifecycle of the surface automatically.
     *
     * @param surfaceHolder The surface holder.
     */
    override fun setVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
        if (released || boundSurfaceHolder === surfaceHolder) return
        clearVideoSurfaceHolder(boundSurfaceHolder)
        if (surfaceHolder == null) return
        boundSurfaceHolder = surfaceHolder
        surfaceHolder.addCallback(this.surfaceHolder)
        // The view may already own a valid surface when the replacement is committed.
        // Registration alone does not promise another surfaceCreated callback.
        if (surfaceHolder.surface.isValid) {
            this.surfaceHolder.surfaceCreated(surfaceHolder)
            val frame = surfaceHolder.surfaceFrame
            this.surfaceHolder.surfaceChanged(surfaceHolder, 0, frame.width(), frame.height())
        }
    }

    /**
     * Clears the [SurfaceHolder] that holds the [Surface] onto which video is being rendered if it
     * matches the one passed. Else does nothing.
     *
     * @param surfaceHolder The surface holder to clear.
     */
    override fun clearVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
        if (surfaceHolder == null || boundSurfaceHolder !== surfaceHolder) return
        if (currentSurface != null && currentSurface !== stagingSurface) {
            this.surfaceHolder.surfaceDestroyed(surfaceHolder)
        }
        boundSurfaceHolder = null
        surfaceHolder.removeCallback(this.surfaceHolder)
    }

    /**
     * Sets the [SurfaceView] onto which video will be rendered. The player will track the lifecycle
     * of the surface automatically.
     *
     * @param surfaceView The surface view.
     */
    override fun setVideoSurfaceView(surfaceView: SurfaceView?) {
        if (released) return
        setVideoSurfaceHolder(surfaceView?.holder)
    }

    /**
     * Clears the [SurfaceView] onto which video is being rendered if it matches the one passed.
     * Else does nothing.
     *
     * @param surfaceView The texture view to clear.
     */
    override fun clearVideoSurfaceView(surfaceView: SurfaceView?) {
        clearVideoSurfaceHolder(surfaceView?.holder)
    }

    /**
     * Sets the [TextureView] onto which video will be rendered. The player will track the lifecycle
     * of the surface automatically.
     *
     * @param textureView The texture view.
     */
    override fun setVideoTextureView(textureView: TextureView?) {
        // Not supported. COMMAND_SET_VIDEO_SURFACE stays advertised because PlayerView only
        // calls setVideoSurfaceView with it, so a PlayerView with surface_type="texture_view"
        // gets no video instead of a crash.
        Timber.w("MPVPlayer does not support TextureView, no video will show")
    }

    /**
     * Clears the [TextureView] onto which video is being rendered if it matches the one passed.
     * Else does nothing.
     *
     * @param textureView The texture view to clear.
     */
    override fun clearVideoTextureView(textureView: TextureView?) {
        // Not supported, see setVideoTextureView.
    }

    /**
     * Gets the size of the video.
     *
     * The video's width and height are `0` if there is no video or its size has not been determined
     * yet.
     *
     * @see Player.Listener.onVideoSizeChanged
     */
    override fun getVideoSize(): VideoSize {
        val width = mpv.getPropertyInt("width")
        val height = mpv.getPropertyInt("height")
        if (width == null || height == null) return VideoSize.UNKNOWN
        return VideoSize(width, height)
    }

    override fun getSurfaceSize(): Size {
        val mpvSize =
            mpv.getPropertyString("android-surface-size")?.split("x") ?: return Size.UNKNOWN
        return try {
            Size(mpvSize[0].toInt(), mpvSize[1].toInt())
        } catch (_: IndexOutOfBoundsException) {
            Size.UNKNOWN
        }
    }

    /** Returns the current [CueGroup]. This list may be empty. */
    override fun getCurrentCues(): CueGroup {
        return CueGroup(emptyList(), 0)
    }

    /** Gets the device information. */
    override fun getDeviceInfo(): DeviceInfo {
        return DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_LOCAL).setMaxVolume(100).build()
    }

    /**
     * Gets the current volume of the device.
     *
     * For devices with [local playback][DeviceInfo.PLAYBACK_TYPE_LOCAL], the volume returned by
     * this method varies according to the current [stream type][C.StreamType]. The stream type is
     * determined by [AudioAttributes.usage] which can be converted to stream type with
     * [Util.getStreamTypeForAudioUsage].
     *
     * For devices with [remote playback][DeviceInfo.PLAYBACK_TYPE_REMOTE], the volume of the remote
     * device is returned.
     */
    override fun getDeviceVolume(): Int {
        return mpv.getPropertyInt("volume") ?: 0
    }

    /** Gets whether the device is muted or not. */
    override fun isDeviceMuted(): Boolean {
        return mpv.getPropertyBoolean("mute") ?: false
    }

    /**
     * Sets the volume of the device.
     *
     * @param volume The volume to set.
     */
    @Deprecated("Deprecated in Java")
    override fun setDeviceVolume(volume: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    override fun setDeviceVolume(volume: Int, flags: Int) {
        mpv.setPropertyInt("volume", volume)
    }

    /** Increases the volume of the device. */
    @Deprecated("Deprecated in Java")
    override fun increaseDeviceVolume() {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    override fun increaseDeviceVolume(flags: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    /** Decreases the volume of the device. */
    @Deprecated("Deprecated in Java")
    override fun decreaseDeviceVolume() {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    override fun decreaseDeviceVolume(flags: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    /** Sets the mute state of the device. */
    @Deprecated("Deprecated in Java")
    override fun setDeviceMuted(muted: Boolean) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE.",
        )
    }

    override fun setDeviceMuted(muted: Boolean, flags: Int) {
        return mpv.setPropertyBoolean("mute", muted)
    }

    override fun mute() {
        mpv.setPropertyBoolean("mute", true)
    }

    override fun unmute() {
        mpv.setPropertyBoolean("mute", false)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) {
        // Not supported; the attributes are fixed by the builder.
        Timber.w("MPVPlayer does not support setAudioAttributes")
    }

    /**
     * Hints the surface with the video frame rate so the OS can pick a matching display rate, as
     * ExoPlayer does by default (fixed source: an exact match or a multiple, so the OS does not
     * settle on a rate like 20Hz for 23.976fps). Seamless switches only (a 120Hz phone panel
     * dropping to 48Hz for 24fps, #338) unless the TV "match refresh rate" setting is on, which
     * also allows a visible mode switch.
     */
    private fun applyFrameRateToSurface(surface: Surface?, frameRate: Float) {
        if (surface == null || !surface.isValid) return
        Timber.d("Surface frame rate hint: ${frameRate}fps (force=$matchRefreshRate)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val strategy =
                        if (matchRefreshRate) Surface.CHANGE_FRAME_RATE_ALWAYS
                        else Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                    surface.setFrameRate(
                        frameRate,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        strategy,
                    )
                } else {
                    surface.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to set surface frame rate")
            }
        }
    }

    /** CE (#833): the subtitle options mpv has now, from the start or the last update. */
    private var appliedSubtitleOptions = subtitleOptions

    /** CE (#300, #308): applies [options] from [mpvSubtitleOptions] to the playing subtitles. */
    fun updateSubtitleOptions(options: Map<String, String>) {
        options.forEach { (name, value) -> mpv.setOptionString(name, value) }
        if (mpvSubtitleNeedsReselect(appliedSubtitleOptions, options)) {
            mpv.reselectSubtitleTrack()
        }
        appliedSubtitleOptions = options
    }

    /** CE (#619): shifts subtitles by [delayMs] (positive = later, negative = earlier). */
    fun setSubtitleDelayMs(delayMs: Int) {
        mpv.setPropertyDouble("sub-delay", delayMs / 1000.0)
    }

    /**
     * A GPU-backed candidate cannot open a silent video with no native window. Give it a
     * private non-displayed surface and assert native pause before any load command.
     * Keep the private resources until serialized native destruction, including failures.
     * This is not a public raw-Surface API; production display still uses SurfaceHolder.
     */
    internal fun beginEngineChangeStaging(): Boolean {
        check(Looper.myLooper() == handler.looper)
        if (released || currentSurface != null || stagingSurface != null ||
            internalMediaItems.isNotEmpty() || playbackState != STATE_IDLE || playWhenReady
        ) return false
        val texture = SurfaceTexture(false)
        val surface = try {
            texture.setDefaultBufferSize(16, 16)
            Surface(texture)
        } catch (error: Exception) {
            texture.release()
            throw error
        }
        if (!surface.isValid) {
            surface.release()
            texture.release()
            return false
        }
        stagingTexture = texture
        stagingSurface = surface
        currentSurface = surface
        mpv.setPropertyBoolean("pause", true)
        mpv.attachSurface(surface)
        mpv.setOptionString("force-window", "yes")
        mpv.setOptionString("vo", videoOutput)
        mpv.setPropertyString("android-surface-size", "16x16")
        selectTrack(MPVTrackType.VIDEO, videoTrackSelection(trackSelectionParameters))
        return true
    }

    /**
     * Staging-only, asynchronous native readback behind previously queued setters.
     * Never block the application thread with a series of native getters. The caller
     * owns an exclusive paused candidate and a bounded timeout; no callback is a failure
     * to qualify, not permission to continue. Do not log the source URL.
     */
    internal fun requestEngineChangeReadback(
        expected: MediaItem,
        result: (EngineChangeNativeReadback?) -> Unit,
    ): Boolean {
        check(Looper.myLooper() == handler.looper)
        val item = internalMediaItems.singleOrNull() ?: return false
        val configuration = item.localConfiguration ?: return false
        if (item != expected || configuration.uri.scheme !in setOf("http", "https") ||
            configuration.drmConfiguration != null || configuration.subtitleConfigurations.isNotEmpty() ||
            !canReadEngineChangeState()
        ) return false
        val epoch = engineChangeLoadEpoch
        return calls.tryPost {
            val readback = try {
                readEngineChangeNativeState()
            } catch (_: Exception) {
                null
            }
            post {
                if (epoch == engineChangeLoadEpoch && internalMediaItems.singleOrNull() === item &&
                    canReadEngineChangeState()
                ) result(readback) else result(null)
            }
        }
    }

    private fun canReadEngineChangeState(): Boolean =
        !released && isPlayerReady && loadState.fileLoaded && !loadState.failed &&
            !loadState.endFileExpected && playbackState == STATE_READY && playerError == null &&
            currentMediaItemIndex == 0 && !playWhenReady && !isPlaying

    // Only called inside the existing serialized native call queue. Never call the
    // blocking MpvCalls getters here (that would enqueue onto the same worker).
    private fun readEngineChangeNativeState(): EngineChangeNativeReadback? {
        val path = mpvLib.getPropertyString("path") ?: return null
        val count = mpvLib.getPropertyInt("playlist-count") ?: return null
        val paused = mpvLib.getPropertyBoolean("pause") ?: return null
        val seekable = mpvLib.getPropertyBoolean("seekable") ?: return null
        val seeking = mpvLib.getPropertyBoolean("seeking") ?: return null
        val ended = mpvLib.getPropertyBoolean("eof-reached") ?: return null
        val position = mpvLib.getPropertyDouble("time-pos") ?: return null
        val speed = mpvLib.getPropertyDouble("speed") ?: return null
        val delay = mpvLib.getPropertyDouble("sub-delay") ?: return null
        val audio = mpvLib.getPropertyString("aid") ?: return null
        val text = mpvLib.getPropertyString("sid") ?: return null
        // Refuse a changing file or unpaused/seeking state during the read sequence.
        if (mpvLib.getPropertyString("path") != path ||
            mpvLib.getPropertyInt("playlist-count") != count ||
            mpvLib.getPropertyBoolean("pause") != paused ||
            mpvLib.getPropertyBoolean("seeking") != seeking ||
            mpvLib.getPropertyBoolean("eof-reached") != ended
        ) return null
        return EngineChangeNativeReadback(path, count, paused, seekable, seeking, ended,
            position, speed, delay, audio, text)
    }

    // Opt-in diagnostic port only. No UI, network media, playlist, or encoded-output admission.
    // The Boolean means queued, not applied; the asynchronous value is native readback only.
    internal fun requestAudioDelayPreview(mediaId: String, delayMs: Int, result: (Int?) -> Unit): Boolean {
        check(Looper.myLooper() == handler.looper)
        val preview = audioDelayPreview ?: return false
        val item = internalMediaItems.singleOrNull() ?: return false
        val uri = item.localConfiguration?.uri ?: return false
        if (released || !isPlayerReady || playbackState != STATE_READY || playerError != null ||
            currentMediaItemIndex != 0 || item.mediaId != mediaId || mediaId.isBlank()) return false
        val paths = when (uri.scheme) {
            "file" -> setOf(uri.path?.takeIf { it.isNotBlank() } ?: return false, uri.toString())
            "content" -> {
                // Separate experimental opt-in. Never reinterpret a provider URI as a file path
                // or grant access; native playback must already own this exact URI.
                if (!enableContentAudioDelayPreview || uri.authority.isNullOrBlank() ||
                    uri.encodedPath.isNullOrBlank() || uri.fragment != null) return false
                setOf(uri.toString())
            }
            else -> return false
        }
        return mpv.requestAudioDelayPreview(preview, paths, delayMs, result)
    }

    // Diagnostic native readback only, not a cached request or a new write.
    internal fun readAudioDelayPreviewMs(): Double? {
        check(Looper.myLooper() == handler.looper)
        if (audioDelayPreview == null || released) return null
        return mpv.getPropertyDouble("audio-delay")?.takeIf { it.isFinite() }?.times(1000.0)
    }

    private fun resetAudioDelayPreview() {
        audioDelayPreview?.let(mpv::resetAudioDelayPreview)
    }

    fun updateZoomMode(enabled: Boolean) {
        if (enabled) {
            mpv.setOptionString("panscan", "1")
            mpv.setOptionString("sub-use-margins", "yes")
            mpv.setOptionString("sub-ass-force-margins", "yes")
        } else {
            mpv.setOptionString("panscan", "0")
            mpv.setOptionString("sub-use-margins", "no")
            mpv.setOptionString("sub-ass-force-margins", "no")
        }
    }

    private val surfaceHolder: SurfaceHolder.Callback =
        object : SurfaceHolder.Callback {
            /**
             * This is called immediately after the surface is first created. Implementations of
             * this should start up whatever rendering code they desire. Note that only one thread
             * can ever draw into a [Surface], so you should not draw into the Surface here if your
             * normal rendering will be in another thread.
             *
             * @param holder The SurfaceHolder whose surface is being created.
             */
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (released || boundSurfaceHolder !== holder || !holder.surface.isValid ||
                    currentSurface === holder.surface
                ) return
                if (currentSurface === stagingSurface && stagingSurface != null) {
                    // Never move the native window while video output still owns the private
                    // decoder. Use the same bounded, video-disabled teardown as ordinary detach.
                    check(detachVideoSurface()) { "Private MPV output did not detach" }
                    Timber.tag("EngineStage").d("Private output detached before display binding")
                }
                currentSurface = holder.surface
                if (currentFrameRate > 0f) {
                    applyFrameRateToSurface(holder.surface, currentFrameRate)
                }
                mpv.attachSurface(holder.surface)
                mpv.setOptionString("force-window", "yes")
                mpv.setOptionString("vo", videoOutput)
                // #460: detaching deselected video; select what the parameters ask for again.
                val vid = videoTrackSelection(trackSelectionParameters)
                selectTrack(MPVTrackType.VIDEO, vid)
                Timber.d("Surface attached: vo=$videoOutput, vid=$vid")
            }

            /**
             * This is called immediately after any structural changes (format or size) have been
             * made to the surface. You should at this point update the imagery in the surface. This
             * method is always called at least once, after [.surfaceCreated].
             *
             * @param holder The SurfaceHolder whose surface has changed.
             * @param format The new [android.graphics.PixelFormat] of the surface.
             * @param width The new width of the surface.
             * @param height The new height of the surface.
             */
            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) {
                if (released || boundSurfaceHolder !== holder || width <= 0 || height <= 0) return
                mpv.setPropertyString("android-surface-size", "${width}x$height")
            }

            /**
             * This is called immediately before a surface is being destroyed. After returning from
             * this call, you should no longer try to access this surface. If you have a rendering
             * thread that directly accesses the surface, you must ensure that thread is no longer
             * touching the Surface before returning from this function.
             *
             * @param holder The SurfaceHolder whose surface is being destroyed.
             */
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // release() detached the surface already.
                if (released || boundSurfaceHolder !== holder ||
                    currentSurface == null || currentSurface === stagingSurface
                ) return
                applyFrameRateToSurface(currentSurface, 0f)
                currentSurface = null
                detachVideoSurface()
            }
        }

    companion object {
        /** Fraction to which audio volume is ducked on loss of audio focus */
        private const val AUDIO_FOCUS_DUCKING = 0.5f

        /** CE (#460): how long the main thread waits for mpv to detach a surface that goes away. */
        private const val SURFACE_DETACH_TIMEOUT_MS = 2_000L

        /** CE (#460): how often [stallCheck] looks at the position. */
        private const val STALL_CHECK_INTERVAL_MS = 1_000L

        /** CE (#711): see [subtitleHttpClient]. */
        private const val SUBTITLE_READ_TIMEOUT_MINUTES = 5L

        /** CE (#711): how long a failed subtitle download waits before it is tried again. */
        private const val SUBTITLE_RETRY_DELAY_MS = 5_000L

        /** CE (#711): the cache folder that holds a folder of downloaded subtitles per player. */
        private const val SUBTITLE_DIR = "mpv-subtitles"

        /** CE (#711): the subtitle folders of the players of this process that are not released. */
        private val liveSubtitleDirs: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * CE (#711): removes the subtitle folders in [parent] that no player of this process uses:
         * those of a process that died (a crash, a kill in the background) before it released its
         * player. A live player's folder is in [liveSubtitleDirs] from before it is created.
         */
        private fun removeStaleSubtitleDirs(parent: File) {
            Thread {
                parent
                    .listFiles()
                    ?.filter { it.name !in liveSubtitleDirs }
                    ?.forEach { it.deleteRecursively() }
            }
                .start()
        }

        private val permanentAvailableCommands: Commands =
            Commands.Builder()
                .addAll(
                    COMMAND_PLAY_PAUSE,
                    // #474: Play after an error loads the item again, and the player waits for
                    // the network after a lost connection (NetworkRecovery).
                    COMMAND_PREPARE,
                    COMMAND_SET_SPEED_AND_PITCH,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    // Without it the media session publishes no queue.
                    COMMAND_GET_TIMELINE,
                    COMMAND_GET_METADATA,
                    COMMAND_GET_AUDIO_ATTRIBUTES,
                    // Not COMMAND_CHANGE_MEDIA_ITEMS: move and replace are not supported. The app
                    // calls addMediaItems directly, which does not check commands.
                    COMMAND_SET_VIDEO_SURFACE,
                    COMMAND_GET_TRACKS,
                    COMMAND_SET_TRACK_SELECTION_PARAMETERS,
                    COMMAND_RELEASE,
                )
                .build()

        private fun JSONObject.optNullableString(name: String): String? {
            return if (this.has(name) && !this.isNull(name)) {
                this.getString(name)
            } else {
                null
            }
        }

        private fun JSONObject.optNullableDouble(name: String): Double? {
            return if (this.has(name) && !this.isNull(name)) {
                this.getDouble(name)
            } else {
                null
            }
        }

        private fun createTracksGroupfromMpvJson(
            json: JSONObject,
            subtitleFile: MpvSubtitleFiles.SubtitleFile? = null,
            id: String? = null,
        ): Tracks.Group {
            val trackType = MPVTrackType.entries.first { it.type == json.optString("type") }

            // CE (#597): mpv names a file added without a title after the file, and the "file" of
            // a subtitle the server delivers is an address with the access key in it. Such a track
            // has no title.
            val externalFile = json.optNullableString("external-filename")
            val title =
                json.optNullableString("title")?.takeUnless {
                    externalFile != null && externalFile.endsWith(it)
                }

            // Base format shared between video, audio and subtitles
            val baseFormat =
                Format.Builder()
                    .setId(id ?: json.optInt("id").toString())
                    .setLabel(title)
                    .setLanguage(json.optNullableString("lang"))
                    .setSelectionFlags(
                        (if (json.optBoolean("default")) C.SELECTION_FLAG_DEFAULT else 0) or
                            // CE (#451): the track dialog marks forced subtitles, as on ExoPlayer.
                            // CE (#597): or a subtitle file added as forced, which mpv cannot
                            // be told.
                            (if (json.optBoolean("forced") || subtitleFile?.forced == true) {
                                C.SELECTION_FLAG_FORCED
                            } else {
                                0
                            }),
                    )
                    .setCodecs(json.optNullableString("codec"))
                    .build()

            // Video, audio and subtitle specific values
            val format =
                when (trackType) {
                    MPVTrackType.VIDEO -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("video/${baseFormat.codecs}")
                            .setWidth(json.optInt("demux-w", Format.NO_VALUE))
                            .setHeight(json.optInt("demux-h", Format.NO_VALUE))
                            .setFrameRate(
                                (json.optNullableDouble("demux-fps") ?: Format.NO_VALUE).toFloat(),
                            )
                            .build()
                    }

                    MPVTrackType.AUDIO -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("audio/${baseFormat.codecs}")
                            .setChannelCount(json.optInt("demux-channel-count", Format.NO_VALUE))
                            .setSampleRate(json.optInt("demux-samplerate", Format.NO_VALUE))
                            .build()
                    }

                    MPVTrackType.SUBTITLE -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("text/${baseFormat.codecs}")
                            .build()
                    }
                }

            val trackGroup = TrackGroup(format)

            return Tracks.Group(
                trackGroup,
                false,
                IntArray(trackGroup.length) { C.FORMAT_HANDLED },
                BooleanArray(trackGroup.length) { json.optBoolean("selected") },
            )
        }

        /**
         * The tracks of mpv's [trackList], then the subtitle files of the item in its order
         * (CE #617), whichever mpv read first. A file mpv does not have yet is listed from what the
         * server says about it (CE #711, see [MpvSubtitleFiles]).
         */
        internal fun getTracks(trackList: String, subtitles: MpvSubtitleFiles): Tracks {
            val trackGroups = mutableListOf<Tracks.Group>()
            val fileTracks = HashMap<Int, JSONObject>()
            try {
                val currentTrackList = JSONArray(trackList)
                for (i in 0 until currentTrackList.length()) {
                    val json = currentTrackList.getJSONObject(i)
                    val file = subtitles.indexOfMpvFile(json.optNullableString("external-filename"))
                    if (file != null) {
                        fileTracks[file] = json
                    } else {
                        trackGroups.add(createTracksGroupfromMpvJson(json))
                    }
                }
            } catch (_: JSONException) {
                return Tracks.EMPTY
            }
            for ((index, file) in subtitles.files.withIndex()) {
                val json = fileTracks[index]
                trackGroups.add(
                    if (json != null) {
                        createTracksGroupfromMpvJson(json, file, subtitles.id(index))
                    } else {
                        subtitleFileTrackGroup(
                            file,
                            subtitles.id(index),
                            subtitles.isWaitingFor(index),
                        )
                    },
                )
            }
            return if (trackGroups.isEmpty()) Tracks.EMPTY else Tracks(trackGroups)
        }

        /**
         * CE (#711): a subtitle file mpv does not have yet, named as mpv will name it: the title
         * and language it is added with, and a codec from its MIME type ("application/pgs" gives
         * "pgs", which the track dialog calls PGS, as mpv's "hdmv_pgs_subtitle").
         */
        private fun subtitleFileTrackGroup(
            file: MpvSubtitleFiles.SubtitleFile,
            id: String,
            selected: Boolean,
        ): Tracks.Group {
            val codec = file.mimeType?.substringAfter('/')
            val format =
                Format.Builder()
                    .setId(id)
                    .setLabel(file.title.ifBlank { null })
                    .setLanguage(file.language.ifBlank { null })
                    .setSelectionFlags(if (file.forced) C.SELECTION_FLAG_FORCED else 0)
                    .setCodecs(codec)
                    .setSampleMimeType("text/$codec")
                    .build()
            return Tracks.Group(
                TrackGroup(format),
                false,
                intArrayOf(C.FORMAT_HANDLED),
                booleanArrayOf(selected),
            )
        }

        /** CE (#711): the tracks of mpv's [trackList], for [MpvSubtitleFiles.onTrackList]. */
        private fun mpvTracks(trackList: String): List<MpvSubtitleFiles.MpvTrack> =
            try {
                val json = JSONArray(trackList)
                (0 until json.length()).map { i ->
                    val track = json.getJSONObject(i)
                    MpvSubtitleFiles.MpvTrack(
                        id = track.optInt("id").toString(),
                        type = track.optString("type"),
                        externalFilename = track.optNullableString("external-filename"),
                        selected = track.optBoolean("selected"),
                    )
                }
            } catch (_: JSONException) {
                emptyList()
            }

        /** A malformed remote URL is a terminal failure, not an exception on the main thread. */
        internal fun admitSubtitleRequest(url: String, subtitles: MpvSubtitleFiles): Request? {
            val request = try {
                Request.Builder().url(url).build()
            } catch (_: IllegalArgumentException) {
                subtitles.downloadFailed(url, retriable = false)
                return null
            }
            subtitles.downloadStarted(url)
            return request
        }

        /** The name of the file at [url], for the log: without the query, which has the key. */
        private fun subtitleFileName(url: String): String =
            url.substringBefore('?').substringAfterLast('/')
    }
}

/** CE (#961): the name of an mpv log level, as mpv's own log prints it. */
internal fun mpvLevelName(level: Int): String =
    when {
        level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_FATAL -> "fatal"
        level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR -> "error"
        level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN -> "warn"
        level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_INFO -> "info"
        else -> "debug"
    }
