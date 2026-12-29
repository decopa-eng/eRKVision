package dev.jdtech.jellyfin.player.local.presentation

import android.net.Uri
import android.os.SystemClock
import android.view.Window
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.device.port.NetworkSignals
import dev.jdtech.jellyfin.application.log.service.PlaybackLog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.application.playback.service.PlayQueue
import dev.jdtech.jellyfin.application.playback.service.PlaybackEvents
import dev.jdtech.jellyfin.application.playback.service.PlaybackReporter
import dev.jdtech.jellyfin.application.playback.service.ResolvePlayback
import dev.jdtech.jellyfin.application.playback.service.StillWatchingPromptController
import dev.jdtech.jellyfin.application.playback.service.StreamSwitches
import dev.jdtech.jellyfin.application.playback.service.TrackPreferences
import dev.jdtech.jellyfin.application.playback.service.TrackSelection
import dev.jdtech.jellyfin.application.playback.service.TrackedItem
import dev.jdtech.jellyfin.application.playback.service.TracksChoice
import dev.jdtech.jellyfin.application.playback.service.trackSelections
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.application.settings.port.MediaSegmentSettings
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import dev.jdtech.jellyfin.application.settings.port.StillWatchingSettings
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.Segment
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.rule.ChapterNavigation
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.Advance
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AfterAutoPlay
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AfterOutroUpNext
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.AtEnd
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.OutroSkip
import dev.jdtech.jellyfin.domain.playback.rule.EndOfItemSteps.UpNextFacts
import dev.jdtech.jellyfin.domain.playback.rule.SegmentDecision
import dev.jdtech.jellyfin.domain.playback.rule.SegmentTracker
import dev.jdtech.jellyfin.domain.playback.rule.SkipTarget
import dev.jdtech.jellyfin.domain.playback.rule.SleepTimer
import dev.jdtech.jellyfin.domain.playback.rule.SleepTimerOption
import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingTracker
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.domain.playback.rule.TrackCandidate
import dev.jdtech.jellyfin.domain.playback.rule.UpNextCountdown
import dev.jdtech.jellyfin.domain.playback.rule.UpNextDecision
import dev.jdtech.jellyfin.domain.playback.rule.autoPlayNextFollowsServer
import dev.jdtech.jellyfin.domain.playback.rule.resolveAutoPlayNext
import dev.jdtech.jellyfin.domain.playback.rule.seriesTrackChoice
import dev.jdtech.jellyfin.http.MediaHttpClient
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.ServerAudioTrack
import dev.jdtech.jellyfin.player.core.domain.models.SubtitleSyncCue
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.local.DeviceSubtitleFiles
import dev.jdtech.jellyfin.player.local.PlaybackSessionStore
import dev.jdtech.jellyfin.player.local.PlayerDevice
import dev.jdtech.jellyfin.player.local.PlayerTexts
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.domain.AutoSyncSubtitleCueParser
import dev.jdtech.jellyfin.player.local.domain.DisplayRefreshRateManager
import dev.jdtech.jellyfin.player.local.engine.readDisplayEvidence
import dev.jdtech.jellyfin.player.local.domain.NeighbourLoader
import dev.jdtech.jellyfin.player.local.domain.NetworkRecovery
import dev.jdtech.jellyfin.player.local.domain.NowPlaying
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.domain.TV_TRICKPLAY_WIDTH_DP
import dev.jdtech.jellyfin.player.local.domain.TrickplayLoader
import dev.jdtech.jellyfin.player.local.domain.TrickplayRegionLoader
import dev.jdtech.jellyfin.player.local.domain.TrickplayTiles
import dev.jdtech.jellyfin.player.local.domain.playerTitle
import dev.jdtech.jellyfin.player.local.domain.playlistItems
import dev.jdtech.jellyfin.player.local.domain.segmentTrackerFrom
import dev.jdtech.jellyfin.player.local.domain.switchFailureText
import dev.jdtech.jellyfin.player.local.engine.EngineLifetime
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import dev.jdtech.jellyfin.player.local.engine.PlayerEngine
import dev.jdtech.jellyfin.player.local.engine.PlayerEngineConfig
import dev.jdtech.jellyfin.player.local.mapping.NETWORK_ERROR_CODES
import dev.jdtech.jellyfin.player.local.mapping.TrackChoices
import dev.jdtech.jellyfin.player.local.mapping.asExternalSubtitles
import dev.jdtech.jellyfin.player.local.mapping.deviceSubtitleConfiguration
import dev.jdtech.jellyfin.player.local.mapping.getTrackNames
import dev.jdtech.jellyfin.player.local.mapping.isNewEndOfItemReport
import dev.jdtech.jellyfin.player.local.mapping.selectTrackAtIndex
import dev.jdtech.jellyfin.player.local.mapping.subtitleConfigurations
import dev.jdtech.jellyfin.player.local.mapping.trackKindOf
import dev.jdtech.jellyfin.player.local.mapping.trackType
import dev.jdtech.jellyfin.settings.presentation.enums.AppVariant
import dev.jdtech.jellyfin.utils.TimberAppLog
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber

/** How long the OS gets to follow the surface frame rate hint before the second log line. */
private const val DISPLAY_RATE_LOG_DELAY_MS = 5_000L

@HiltViewModel
class PlayerViewModel
@Inject
constructor(
    private val device: PlayerDevice,
    private val texts: PlayerTexts,
    private val mediaSessions: PlayerMediaSessions,
    private val playlistManager: PlaylistManager,
    private val media: PlaybackMedia,
    private val savedTrackPreferences: SeriesTrackPreferences,
    private val account: CurrentAccount,
    private val playerSettings: PlayerSettings,
    private val stillWatchingSettings: StillWatchingSettings,
    private val segmentSettings: MediaSegmentSettings,
    private val savedStateHandle: SavedStateHandle,
    private val playbackEvents: PlaybackEvents,
    private val sessionStore: PlaybackSessionStore,
    private val mediaHttpClient: MediaHttpClient,
    private val appVariant: AppVariant,
    private val engines: Map<PlayerEngineId, @JvmSuppressWildcards PlayerEngine>,
    /** CE (#765): the start, progress and stop reports to the server. */
    private val playbackReporter: PlaybackReporter,
    /** CE (#837): the streaming quality of the network in use. */
    private val resolvePlayback: ResolvePlayback,
    /** CE (#450, #998): the networks, while waiting for one after the connection was lost. */
    private val networkSignals: NetworkSignals,
    private val connectivity: NetworkConnectivity,
    private val playbackLog: PlaybackLog, // CE (#961): for the log About exports.
    deviceSubtitleFiles: DeviceSubtitleFiles,
) : ViewModel(), Player.Listener {
    val player: Player get() = engineOwner.player
    val activePlayer: StateFlow<Player> get() = engineOwner.players
    private val playbackSurface = PlaybackSurfaceOwner<Player>()
    private val playbackCallbacks = PlaybackCallbackOwner(this)
    private val navigation = PlaybackNavigation(viewModelScope)
    private val engineChange = EngineChangeLive(viewModelScope)

    fun bindPlaybackSurface(owner: Any, apply: (Player?) -> Unit) {
        playbackSurface.bind(owner, player, apply)
    }

    fun unbindPlaybackSurface(owner: Any) {
        try { playbackSurface.unbind(owner) } catch (e: Exception) { Timber.e(e, "Playback surface detach failed") }
    }

    private val engineOwner: PlaybackEngineOwner
    private val enginePlayer: EnginePlayer get() = engineOwner.enginePlayer

    /** CE (#853): the subtitle files loaded from the device. */
    private val deviceSubtitles: DeviceSubtitleTracks

    /** CE (#853): a subtitle file reloads the same streams, see [swapInQueue]. */
    private val playlistSwap = PlaylistSwap()

    /**
     * The only media session for [player], on phone and TV alike. Media3 does not allow two
     * sessions with the same ID, so the activities and screens must not build their own.
     */
    private var mediaSession: MediaSession? = null

    /** Read once per player session. The setting is only offered on phones. */
    /** CE (#681): the segments on the seek bar. Read once per player session. */
    private val segmentsOnSeekBar: Boolean = segmentSettings.onSeekBar

    val isBackgroundAudioEnabled: Boolean = playerSettings.backgroundAudio

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemId = null,
                currentItemTitle = "",
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
                showStillWatching = false,
                stillWatchingTimeoutSeconds = 30,
            ),
        )
    val uiState = _uiState.asStateFlow()

    /**
     * CE (#126, ADR 0004): position, duration and play state, updated every [PROGRESS_TICK_MS]
     * while something collects it (the TV player). Phone doesn't collect it, so there it never
     * runs. Each tick also refreshes the playing snapshot, as the TV screen's own poll loop did.
     */
    val progress: StateFlow<PlaybackProgress> = flow {
        while (true) {
            refreshPlayingSnapshot()
            val duration = player.duration
            emit(
                PlaybackProgress(
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = if (duration == C.TIME_UNSET) 0L else duration,
                    isPlaying = player.isPlaying,
                ),
            )
            delay(PROGRESS_TICK_MS)
        }
    }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000L),
            PlaybackProgress(positionMs = 0L, durationMs = 0L, isPlaying = false),
        )

    // Buffered so transient events (e.g. NavigateBack on STATE_ENDED, error toasts) are not
    // dropped if the collector is paused mid-config-change. trySend on a rendezvous channel
    // silently fails when nobody is collecting.
    private val eventsChannel = Channel<PlayerEvents>(Channel.BUFFERED)
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    data class UiState(
        /** The item currently loaded in the player. `null` until the first transition fires. */
        val currentItemId: ItemId?,
        val currentItemTitle: String,
        /** The segment the skip button is for, while playback is in one set to ask. */
        val currentSegment: Segment?,
        val currentSkipButtonStringRes: Int,
        /**
         * CE (#271): the skip button's first seconds in [currentSegment]. After that the UI shows
         * it only while the controls are visible.
         */
        val skipButtonInWindow: Boolean = false,
        /**
         * CE (#681): every segment of the current item, whatever its action, for the seek bar.
         * Empty until they are loaded, and with the seek bar setting off.
         */
        val currentSegments: List<Segment> = emptyList(),
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val chapterTimeline: ChapterNavigation.Timeline = ChapterNavigation.Timeline(),
        val fileLoaded: Boolean,
        val showStillWatching: Boolean,
        val stillWatchingTimeoutSeconds: Int,
        /**
         * CE (#367): when the still-watching prompt times out, in [SystemClock.elapsedRealtime]
         * time. The dialog counts down to it, so it shows the time really left after the app was in
         * the background.
         */
        val stillWatchingEndsAtMs: Long = 0L,
        val stillWatchingPromptId: String = "",
        /** CE (#131): the item in the player, for the TV overlay (series name, episode line). */
        val currentItem: PlayerItem? = null,
        /** CE (#452): the series of the item, the phone player's line above [currentItemTitle]. */
        val currentItemSeriesName: String? = null,
        /**
         * CE (#450): the connection was lost; the player loads again by itself when the network is
         * back. The phone player shows a spinner and a line saying so.
         */
        val waitingForNetwork: Boolean = false,
    )

    private val _queue = MutableStateFlow<List<Item>>(emptyList())

    /**
     * CE (#131): the queued items after the current one, for the TV player's queue row. Phone
     * doesn't read it. Jump to one with [playQueueItem].
     */
    val queue: StateFlow<List<Item>> = _queue.asStateFlow()

    /**
     * CE (#298): the sleep timer, for this player session only. [sleepTimerState] has its setting
     * and the time until it pauses, updated every second while it runs.
     */
    private val sleepTimer = SleepTimer()
    private var sleepTimerJob: Job? = null

    /** CE (#450): waiting for the network after the connection was lost. */
    private val networkRecovery =
        NetworkRecovery(NETWORK_ERROR_CODES) { SystemClock.elapsedRealtime() }
    private var lastNetworkError: PlaybackException? = null
    private var networkWatchJob: Job? = null
    private var networkRetryJob: Job? = null

    /** The item the sleep timer stopped at the end of, until playback resumes. */
    private var sleepTimerEndedItemId: String? = null
    private val _sleepTimerState = MutableStateFlow(SleepTimerState(SleepTimerOption.Off, null))
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    /** The sleep timer choices, with a one-minute one in debuggable builds for testing. */
    val sleepTimerChoices: List<SleepTimerOption> =
        SleepTimerOption.choices(debug = device.isDebuggable)

    /**
     * [remainingMs] is the time until the timer pauses: on the clock for a duration, until the end
     * of the item (at the current speed) for [SleepTimerOption.EndOfItem], `null` when unknown.
     */
    data class SleepTimerState(val option: SleepTimerOption, val remainingMs: Long?)

    /**
     * CE (#272): the "Up next" card at the end of an episode, `null` while it is hidden. Updated
     * every [UP_NEXT_TICK_MS] by [updateUpNext]; the card's buttons call [playUpNextNow] and
     * [cancelUpNext].
     */
    private val upNextCountdown = UpNextCountdown()
    private val _upNext = MutableStateFlow<UpNextState?>(null)
    val upNext: StateFlow<UpNextState?> = _upNext.asStateFlow()

    /**
     * The next item, for the "Up next" card. [secondsLeft] and [fractionLeft] (1 to 0) are the
     * countdown to it; both are null when autoplay is off, as nothing starts by itself then.
     */
    data class UpNextState(
        val itemId: ItemId,
        val title: String,
        /** `S01E02`, or null for an item without season and episode numbers. */
        val episodeLabel: String?,
        val imageUri: Uri?,
        val secondsLeft: Int?,
        val fractionLeft: Float?,
    )

    private var items: List<PlayerItem> by playlistItems(playbackEvents)

    /**
     * CE (#296, #580, #596): which audio and subtitle tracks play, and what a track picked by hand
     * is remembered as (#970, step 16).
     */
    private val trackPreferences =
        TrackPreferences(
            savedTrackPreferences,
            account,
            viewModelScope,
            Dispatchers.IO,
            TimberAppLog("PlayerViewModel"),
        )

    private val displayRefreshRateManager = DisplayRefreshRateManager(playerSettings)
    private var loggedDisplayFrameRate: Float? = null
    private var displayRateLogJob: Job? = null
    var playWhenReady = true
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    // CE (#271): which segment playback is in and what to do about it. Built from the settings
    // in init.
    private var segmentTracker =
        SegmentTracker(
            actions = emptyMap(),
            buttonDurationMs = 0L,
            nextEpisodeThresholdMs = 0L,
            autoSkipOnlyInPip = false,
        )

    var playbackSpeed: Float = 1f

    /**
     * Bitrate cap in bits per second, 0 = original quality: the one the queue's streams are asked
     * for with. CE (#837): the setting of the network in use ([ResolvePlayback.maxBitrateSetting]).
     */
    var maxBitrate: Int = 0
        private set

    var isInPictureInPictureMode: Boolean = false

    // "Are you still watching?" — prompt fires after N consecutive auto-advanced episodes
    // OR M minutes without a user touch. Either threshold can be disabled by setting it
    // to 0 in settings.
    private val stillWatchingTracker: StillWatchingTracker
    private val stillWatchingPrompt = StillWatchingPromptController(viewModelScope, SystemClock::elapsedRealtime, { prompt ->
        _uiState.update { it.copy(showStillWatching = prompt != null,
            stillWatchingEndsAtMs = prompt?.endsAtMs ?: 0L, stillWatchingPromptId = prompt?.id.orEmpty()) }
    })

    /**
     * CE (ADR 0003, P7): the end of an item in steps, over the sleep timer, the "Up next" countdown
     * and the still-watching tracker. The view model carries out what each step returns.
     */
    private val endOfItem: EndOfItemSteps

    // Armed immediately before an app-initiated seekToNextMediaItem() (auto-advance). Because
    // pauseAtEndOfMediaItems is on, the app performs that transition as an explicit seek, which
    // surfaces in onPositionDiscontinuity as DISCONTINUITY_REASON_SEEK — indistinguishable from a
    // user seek without this hint. onPositionDiscontinuity checks and clears the flag so it does
    // not treat our own advance as a user interaction (which would reset the still-watching
    // counter and refresh the inactivity timer). The flag persists until the callback fires rather
    // than being cleared right after the seek call, so it holds whether a backend delivers the
    // discontinuity synchronously from seekTo() (mpv) or later on the main looper.
    private var pendingAutoAdvanceSeek = false

    /**
     * Whether to start the next item by itself at the end of an item: the "Play next episode
     * automatically" preference, which follows the Jellyfin user's `enableNextEpisodeAutoPlay`
     * unless it is set to always or never. Resolved once per player session and started here, at
     * construction, so the end of an item does not wait on the network. The server is only asked
     * when the preference follows it; if that fails (offline, network error) it falls back to
     * autoplay. Only affects what happens automatically: next/previous, the outro "Next episode"
     * button and remote controls always work, and the queue is the same either way.
     */
    private val autoPlayNext: Deferred<Boolean> = viewModelScope.async {
        val pref = playerSettings.autoPlayNext
        val server =
            if (autoPlayNextFollowsServer(pref)) {
                try {
                    account.autoPlayNextEpisode()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Could not read the server's next episode autoplay setting")
                    null
                }
            } else {
                null
            }
        resolveAutoPlayNext(pref, server).also { Timber.d("Autoplay next item: $it") }
    }

    val subtitleOffsetUs = AtomicLong(0L)

    /**
     * CE (#619): the playing item's duration for `SubtitleOffsetRenderer`, which runs on the
     * playback thread and must not ask the player itself.
     */
    private val itemDurationUs = AtomicLong(C.TIME_UNSET)

    private fun updateItemDuration() {
        val durationMs = player.duration
        itemDurationUs.set(if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs * 1000)
        _uiState.update { it.copy(chapterTimeline = ChapterNavigation.Timeline(player.currentMediaItem?.mediaId, durationMs.takeIf { it != C.TIME_UNSET })) }
    }

    private val _subtitleDelay = MutableStateFlow(0)

    /**
     * CE (#619): the subtitle delay of the playing item. The sheets collect it, so they show 0
     * again when the next item starts while they are open.
     */
    val subtitleDelay: StateFlow<Int> = _subtitleDelay.asStateFlow()

    val subtitleDelayMs: Int
        get() = _subtitleDelay.value

    private val _tracksVersion = MutableStateFlow(0)

    /**
     * CE (#619): goes up on every track change, so a sheet that lists [trackChoices] reads them
     * again: the next item's tracks arrive after the item itself.
     */
    val tracksVersion: StateFlow<Int> = _tracksVersion.asStateFlow()

    /** The item [subtitleDelay] belongs to. */
    @Volatile private var subtitleDelayItemId: String? = null

    /**
     * CE (#650): the subtitle delay of the item [mediaId], for `SubtitleDelayMediaPeriod` on the
     * playback thread. Only the playing item has one: the next item, buffered ahead, starts at 0.
     */
    private fun subtitleDelayUsFor(mediaId: String): Long =
        if (mediaId == subtitleDelayItemId) subtitleOffsetUs.get() else 0L

    private val _currentTrackCues = MutableStateFlow<List<SubtitleSyncCue>>(emptyList())

    private val _isLoadingCues = MutableStateFlow(false)
    val isLoadingCues: StateFlow<Boolean> = _isLoadingCues.asStateFlow()

    private val _observedLiveCues = Collections.synchronizedList(mutableListOf<SubtitleSyncCue>())
    private val _liveTrackCues = MutableStateFlow<List<SubtitleSyncCue>>(emptyList())

    /** CE (#619): Combined cues from parsed external file or observed live stream. */
    val activeCues: StateFlow<List<SubtitleSyncCue>> =
        combine(_currentTrackCues, _liveTrackCues) { parsed, live -> parsed.ifEmpty { live } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private var cueLoadingJob: Job? = null

    /** The item and track the cues are for, so the same track is not loaded twice. */
    private var loadedCueKey: String? = null

    /** CE (#619): adjusts subtitle delay for the active item. */
    fun setSubtitleDelay(delayMs: Int) {
        val clamped = delayMs.coerceIn(-180_000, 180_000)
        if (clamped == subtitleDelayMs) return
        engineChange.invalidate()
        _subtitleDelay.value = clamped
        // ExoPlayer: SubtitleOffsetRenderer picks the new delay up on its next render, also
        // while paused, so the player is not asked to seek.
        subtitleOffsetUs.set(clamped * 1000L)
        // mpv shifts its subtitles itself.
        enginePlayer.setSubtitleDelayMs(clamped)
    }

    /** The subtitle track the cues were last collected for, see [onTracksChanged]. */
    private var selectedTextCueKey: String? = null

    private fun textTrackFormat(trackIndex: Int): Format? =
        if (trackIndex < 0) null
        else supportedGroups(C.TRACK_TYPE_TEXT).getOrNull(trackIndex)?.mediaTrackGroup?.getFormat(0)

    private fun cueKey(trackIndex: Int, format: Format): String =
        "${player.currentMediaItem?.mediaId}|$trackIndex|${format.id}|${format.language}|${format.label}"

    /**
     * CE (#619): Drops the cues of the previous track or item, and any load still running.
     * [keepLiveCues] keeps the ones seen on screen: they are the playing track's.
     */
    private fun clearSubtitleCues(keepLiveCues: Boolean = false) {
        cueLoadingJob?.cancel()
        cueLoadingJob = null
        loadedCueKey = null
        _currentTrackCues.value = emptyList()
        if (!keepLiveCues) {
            synchronized(_observedLiveCues) { _observedLiveCues.clear() }
            _liveTrackCues.value = emptyList()
        }
        _isLoadingCues.value = false
    }

    /**
     * CE (#619): loads the dialogue cues of the subtitle track at [trackIndex] of [trackChoices],
     * for the sync sheet. -1 (no subtitles) clears them. Asking again for the track whose cues are
     * loaded or loading does nothing. Main thread only.
     */
    fun loadCuesForActiveTrack(trackIndex: Int) {
        val format = textTrackFormat(trackIndex)
        val key = format?.let { cueKey(trackIndex, it) }
        if (key != null && key == loadedCueKey) return

        clearSubtitleCues(keepLiveCues = key != null && key == selectedTextCueKey)
        val item = currentPlayerItem()
        if (format == null || item == null) return
        loadedCueKey = key

        // The player prefixes the id it was given with its source's index ("1:<uri>").
        val formatId = format.id
        val files = item.externalSubtitles
        // CE (#853): a file from the device is read from its copy, found by its place in the list.
        val extSub =
            deviceSubtitles.fileOfTrack(trackIndex)?.let { listOf(it).asExternalSubtitles()[0] }
                ?: files.firstOrNull {
                    val uri = it.uri.toString()
                    formatId == uri || formatId?.substringAfter(':') == uri
                }
                ?: files.firstOrNull {
                    // mpv gives no language where the item has "".
                    it.language.ifBlank { null }.equals(format.language?.ifBlank { null }, true) &&
                        it.title.equals(format.label, ignoreCase = true)
                }
        // An embedded track has no file to read: its cues are the ones onCues sees.
        val uri = extSub?.uri ?: return
        val subtitleUrl = uri.toString()

        _isLoadingCues.value = true
        // Runs on the main thread, only the reading on IO, so the state is written in one place,
        // and a newer load cancels this one before it can publish anything.
        cueLoadingJob = viewModelScope.launch {
            val parsed =
                try {
                    withContext(Dispatchers.IO) {
                        val text =
                            // A local file: a download's or a device file's copy, a bare path.
                            if (uri.scheme == "file" || uri.scheme == null) {
                                val file = java.io.File(uri.path.orEmpty())
                                if (file.exists() && file.length() <= MAX_SUBTITLE_BYTES) {
                                    file.readText()
                                } else ""
                            } else {
                                fetchSubtitleTextSafely(subtitleUrl)
                            }
                        if (text.isBlank()) null
                        else AutoSyncSubtitleCueParser.parse(text, subtitleUrl)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Could not load subtitle cues for sync")
                    null
                }
            // Nothing loaded: the next request for this track tries again.
            if (parsed.isNullOrEmpty()) loadedCueKey = null
            _currentTrackCues.value = parsed.orEmpty()
            _isLoadingCues.value = false
            cueLoadingJob = null
        }
    }

    private suspend fun fetchSubtitleTextSafely(url: String): String =
        suspendCancellableCoroutine { continuation ->
            val client =
                mediaHttpClient
                    .client()
                    .newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .callTimeout(java.time.Duration.ofSeconds(8))
                    .readTimeout(java.time.Duration.ofSeconds(5))
                    .build()

            val request = okhttp3.Request.Builder().url(url).build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (continuation.isActive) {
                            continuation.resume("")
                        }
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        // Whatever happens while the body is read, resume: OkHttp calls neither
                        // callback again after this one throws, and the load would never end.
                        val text =
                            try {
                                response.use { resp ->
                                    val body = resp.body
                                    if (
                                        !resp.isSuccessful ||
                                            body == null ||
                                            body.contentLength() > MAX_SUBTITLE_BYTES
                                    ) {
                                        ""
                                    } else {
                                        val source = body.source()
                                        source.request(MAX_SUBTITLE_BYTES)
                                        val buffer = source.buffer
                                        buffer.readString(
                                            minOf(buffer.size, MAX_SUBTITLE_BYTES),
                                            java.nio.charset.StandardCharsets.UTF_8,
                                        )
                                    }
                                }
                            } catch (e: Exception) {
                                Timber.w(e, "Could not read subtitle cues for sync")
                                ""
                            }
                        if (continuation.isActive) continuation.resume(text)
                    }
                },
            )
        }

    init {
        sessionStore.onSessionCreated()

        maxBitrate = resolvePlayback.maxBitrateSetting()

        // CE: the switch turns the whole prompt off, whatever the thresholds say.
        val enabled = stillWatchingSettings.enabled
        val episodes = stillWatchingSettings.afterEpisodes
        val minutes = stillWatchingSettings.afterMinutes
        stillWatchingTracker =
            StillWatchingTracker(
                autoAdvanceThreshold =
                    if (enabled) episodes.coerceAtLeast(0) else StillWatchingTracker.OFF,
                inactivityThresholdMs =
                    if (!enabled || minutes <= 0) StillWatchingTracker.OFF_MS
                    else minutes * 60_000L,
            )
        stillWatchingTracker.reset(nowMs = SystemClock.elapsedRealtime())
        val promptTimeoutSeconds = stillWatchingSettings.promptTimeoutSeconds.coerceAtLeast(5)
        _uiState.update { it.copy(stillWatchingTimeoutSeconds = promptTimeoutSeconds) }
        endOfItem =
            EndOfItemSteps(sleepTimer, upNextCountdown, stillWatchingTracker, promptTimeoutSeconds)

        segmentTracker = segmentTrackerFrom(segmentSettings)
        playbackLog.begin() // CE (#961): before the engine, which logs its device rules.

        // CE (#764): build the initial engine.
        val playerBackend = playerSettings.backend
        val engine =
            PlayerEngineId.fromPreference(playerBackend)?.let(engines::get)
                ?: throw RuntimeException("$playerBackend is not a valid player backend")
        engineOwner = PlaybackEngineOwner(
            EngineLifetime.create(
                engine,
                engineConfig(),
            ),
        )
        playlistManager.bindPlaybackEngine { engineOwner.engineId }
        deviceSubtitles =
            DeviceSubtitleTracks(
                deviceSubtitleFiles,
                PlayerTextTracks { player },
                viewModelScope,
                currentItemId = { currentPlayerItem()?.itemId },
                // mpv adds it to the file that plays; ExoPlayer loads the item again.
                addToPlaying = {
                    if (!enginePlayer.addSubtitleFile(deviceSubtitleConfiguration(it))) {
                        swapInQueue(items, subtitlesChanged = true)
                    }
                },
            ) {
                eventsChannel.trySend(PlayerEvents.DeviceSubtitleFailed(it))
            }

        // Each player has its own media session (#187); background audio owns the service.
        val session = mediaSessions.create(player)
        mediaSession = session
        if (isBackgroundAudioEnabled) mediaSessions.startBackground(session)

        // CE (#272): the up-next countdown also runs in the background.
        viewModelScope.launch {
            while (true) {
                updateUpNext(autoPlayNext.await())
                delay(UP_NEXT_TICK_MS)
            }
        }
    }

    fun attachWindow(window: Window) {
        clearDisplayRateLog()
        displayRefreshRateManager.attachWindow(window)
        handleDisplayRefreshRate(player.currentTracks)
    }

    fun detachWindow(window: Window) {
        if (displayRefreshRateManager.detachWindow(window)) clearDisplayRateLog()
    }

    fun initializePlayer(
        itemId: ItemId,
        itemKind: String,
        startFromBeginning: Boolean,
        mediaSourceId: MediaSourceId? = null,
        shuffle: Boolean = false,
    ) {
        engineChange.invalidate()
        if (!playbackCallbacks.bind(player)) return
        playbackLog.startItem(listOf("Item: $itemKind ${itemId.asString()}"))

        navigation.launch {
            var failure: Exception? = null
            val startItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = ItemKind.fromName(itemKind),
                        mediaSourceId = mediaSourceId,
                        startFromBeginning = startFromBeginning,
                        shuffle = shuffle,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    failure = e
                    null
                }

            ensureActive()
            if (startItem == null) {
                Timber.e("No start item, stopping player initialization")
                // CE (#131, #374): the screen handles the sole startup error.
                eventsChannel.trySend(PlayerEvents.PlayerError.startFailed(failure))
                return@launch
            }

            val mediaItem = stageInitialMediaItem(
                build = { startItem.buildMediaItemWithoutReport() },
                onFailure = { error ->
                    Timber.e(error, "Failed to prepare the initial media item")
                    eventsChannel.trySend(PlayerEvents.PlayerError.startFailed(error))
                },
            ) ?: return@launch
            ensureActive()

            streamSwitches.onQueueReplaced(startItem.streamCap)
            items = mutableListOf(startItem)
            currentMediaItemIndex = 0

            val startPosition =
                PlayQueue.startPositionMs(
                    savedMs = playbackPosition,
                    itemMs = items.getOrNull(currentMediaItemIndex)?.playbackPosition,
                ) ?: C.TIME_UNSET

            // Read the series track choice alongside buffering.
            startItem.seriesId?.let { trackPreferences.readAhead(it) }
            playbackReporter.onStreamQueued(startItem.toReportedStream())
            player.setMediaItems(listOf(mediaItem), 0, startPosition)
            player.prepare()
            player.play()

            // Fetch the deferred episode list while playback buffers.
            launch { playlistManager.loadQueue() }
        }
    }

    private fun engineConfig() = PlayerEngineConfig(mediaHttpClient.client(), subtitleOffsetUs::get,
        itemDurationUs::get, ::subtitleDelayUsFor, viewModelScope)

    private fun PlayerItem.buildMediaItemWithoutReport(): MediaItem =
        buildPlaybackMediaItem(artworkUri?.let { resolveArtworkUri(it) },
            subtitleConfigurations(this, deviceSubtitles.of(itemId), texts.externalSubtitle))

    private fun PlayerItem.toMediaItem(): MediaItem {
        playbackReporter.onStreamQueued(toReportedStream())
        return buildMediaItemWithoutReport()
    }

    /** CE (#131): restart at a queued item; the normal transition loads neighbours. */
    fun playQueueItem(itemId: ItemId) {
        markUserInteraction()
        navigation.launch { jumpToQueued(itemId) }
    }

    /**
     * CE (R10): play [itemId], an episode picked in the phone player's episode sheet, from its
     * beginning. An episode in the queue (the playing season, once [PlaylistManager.loadQueue] has
     * run) is jumped to as [playQueueItem] does; any other starts over as the episode page's Play
     * would, in this player.
     */
    fun playEpisode(itemId: ItemId) {
        markUserInteraction()
        navigation.launch {
            playlistManager.loadQueue()
            ensureActive()
            if (!jumpToQueued(itemId)) {
                initializePlayer(
                    itemId = itemId,
                    itemKind = ItemKind.EPISODE.serialName,
                    startFromBeginning = true,
                )
            }
        }
    }

    /** Restarts the player's playlist at [itemId] if it is queued. False when it is not. */
    private suspend fun jumpToQueued(itemId: ItemId): Boolean {
        val playerItem =
            try {
                playlistManager.jumpTo(itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Could not jump to queue item ${itemId.asString()}")
                null
            }
        kotlin.coroutines.coroutineContext.ensureActive()
        if (playerItem == null) return false
        refreshPlayingSnapshot()
        streamSwitches.onQueueReplaced(playerItem.streamCap)
        items = mutableListOf(playerItem)
        player.setMediaItems(listOf(playerItem.toMediaItem()), 0, 0L)
        player.prepare()
        player.play()
        return true
    }

    /** Downloaded items store their images relative to filesDir; the session needs a file URI. */
    private fun resolveArtworkUri(uri: Uri): Uri =
        if (uri.scheme == null) {
            Uri.fromFile(device.internalFiles.resolve(uri.path.orEmpty().removePrefix("/")))
        } else {
            uri
        }

    /**
     * Turn video decoding off while the activity is in the background with background audio
     * playing, and back on when it returns. Nothing is drawn then, so decoding only costs battery.
     */
    fun setVideoEnabled(enabled: Boolean) {
        val isEnabled = C.TRACK_TYPE_VIDEO !in player.trackSelectionParameters.disabledTrackTypes
        if (isEnabled == enabled) return
        if (!enabled) {
            displayRefreshRateManager.reset()
            clearDisplayRateLog()
        }
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
                .build()
    }

    private fun releasePlayer() {
        engineChange.close()
        streamSwitches.close()
        navigation.close()
        stillWatchingPrompt.invalidate()
        endDecisionEpoch++
        segmentLoadEpoch++
        deferredWork = null
        segmentTracker.setSegments(emptyList())
        endNetworkWait()
        displayRefreshRateManager.reset()
        clearDisplayRateLog()
        // Clear the stop snapshot before release can emit a second transition.
        refreshPlayingSnapshot()
        val stopped = playbackReporter.onPlayerReleased()

        _uiState.value.currentTrickplay?.loader?.release()
        _uiState.update { it.copy(currentTrickplay = null) }
        sleepTimerJob?.cancel()
        sleepTimer.clear()
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        val released = mediaSession
        mediaSession = null
        releasePlayerOwnership(
            detachSurface = playbackSurface::close,
            detachListener = playbackCallbacks::close,
            stopBackground = { if (isBackgroundAudioEnabled && released != null) mediaSessions.stopBackground(released) },
            releaseSession = { released?.release() },
            releaseEngine = engineOwner::close,
            onFailure = { Timber.e(it, "Playback ownership cleanup failed") },
        )

        playbackEvents.onPlaying(null)
        stopped?.let { playbackReporter.reportStopped(it) }
    }

    /**
     * Copy the player's position and duration into [PlaybackReporter.playing], if the player is
     * still on that item and both values are known. Unknown values are skipped so the last good
     * ones are kept: mpv resets its position and duration as soon as it starts loading the next
     * file, before it reports the item change.
     *
     * Called from the periodic progress and segment updates, from the UI poll loops, and right
     * before every app-initiated item change, so a stop report uses a recent position.
     */
    fun refreshPlayingSnapshot() {
        val current = playbackReporter.playing ?: return
        if (player.currentMediaItem?.mediaId != current.itemId.asString()) return
        val position = player.currentPosition
        val duration = player.duration
        if (position < 0 || duration == C.TIME_UNSET || duration <= 0) return
        playbackReporter.updatePosition(positionMs = position, durationMs = duration)
    }

    /**
     * CE (#616): [refreshPlayingSnapshot] for a move on to the next item (an outro skip, the "Up
     * next" card, autoplay). From inside the outro that closes the item, the item counts as
     * finished, also when that outro starts before the 90 % at which a stop marks an item played.
     * Only call this when the item is certain to be left: the mark stays on the snapshot.
     */
    private fun refreshPlayingSnapshotMovingOn() {
        refreshPlayingSnapshot()
        val current = playbackReporter.playing ?: return
        val outroStartMs =
            current.durationMs?.let { segmentTracker.closingOutroStartMs(it, true) } ?: return
        if (current.positionMs >= outroStartMs) playbackReporter.markFinished()
    }

    fun updatePlaybackProgress() {
        Timber.d("Updating playback progress")
        reportProgress(seq = playbackReporter.newProgressReport(), onlyIfToldPaused = false)
    }

    /**
     * CE (#674): playback started. A resume that had to buffer first was reported as paused, so
     * correct that now; after any other report this sends nothing, so a stall adds no reports.
     */
    private fun reportPlayingIfToldPaused() {
        reportProgress(seq = playbackReporter.latestProgressReport, onlyIfToldPaused = true)
    }

    /**
     * CE (#765): what [PlaybackReporter.reportProgress] reads of the player when it sends a report,
     * and [PlaybackReporter.sendPlaybackStart] for the start's position (#868).
     */
    private val reportedPlayer =
        object : PlaybackReporter.ReportedPlayer {
            override fun currentMediaId(): String? = player.currentMediaItem?.mediaId

            override fun isTranscoded(itemId: ItemId): Boolean =
                items.firstOrNull { it.itemId == itemId }?.isTranscoded == true

            override fun isPlaying(): Boolean = player.isPlaying

            override fun currentPositionMs(): Long = player.currentPosition
        }

    private fun reportProgress(seq: Long, onlyIfToldPaused: Boolean) {
        viewModelScope.launch(Dispatchers.Main) {
            refreshPlayingSnapshot()
            savedStateHandle["position"] = player.currentPosition
            playbackReporter.reportProgress(seq, onlyIfToldPaused, reportedPlayer)
        }
    }

    /**
     * Inspect the player's current position and update the UI to reflect the configured action for
     * any segment it has entered. Suspends rather than launching its own coroutine so the
     * activity's per-second poll loop can call it directly without paying for an extra
     * `viewModelScope.launch` each tick (PR #20 review). The decisions are [SegmentTracker]'s
     * (#271).
     */
    suspend fun updateCurrentSegment() =
        withContext(Dispatchers.Main) {
            refreshPlayingSnapshot()
            val decision =
                segmentTracker.update(
                    positionMs = player.currentPosition,
                    durationMs = player.duration,
                    hasNextItem = player.hasNextMediaItem(),
                    inPictureInPicture = isInPictureInPictureMode,
                    isPlaying = player.isPlaying,
                )
            when (decision) {
                SegmentDecision.None -> {
                    if (_uiState.value.currentSegment != null) {
                        _uiState.update {
                            it.copy(currentSegment = null, skipButtonInWindow = false)
                        }
                    }
                }
                is SegmentDecision.Ask -> {
                    Timber.tag("SegmentInfo").d("Asking to skip %s", decision.segment)
                    _uiState.update {
                        it.copy(
                            currentSegment = decision.segment,
                            currentSkipButtonStringRes =
                                skipButtonText(decision.segment, decision.target),
                            skipButtonInWindow = decision.inButtonWindow,
                        )
                    }
                }
                is SegmentDecision.AutoSkip -> autoSkip(decision)
            }
        }

    /** Automatic skip: closing outros share sleep-timer and up-next policy (#298, #272). */
    private suspend fun autoSkip(decision: SegmentDecision.AutoSkip) {
        val clearSegment = {
            _uiState.update { it.copy(currentSegment = null, skipButtonInWindow = false) }
        }
        when (val step = endOfItem.atOutroSkip(decision.target, SystemClock.elapsedRealtime())) {
            OutroSkip.SleepTimerStops -> {
                clearSegment()
                fireSleepTimer()
            }
            OutroSkip.UpdateUpNextFirst -> {
                val mediaId = player.currentMediaItem?.mediaId ?: return segmentTracker.retryAutoSkip(decision)
                val index = player.currentMediaItemIndex
                val epoch = endDecisionEpoch
                val autoPlay = try { autoPlayNext.await() } catch (e: CancellationException) {
                    segmentTracker.retryAutoSkip(decision)
                    throw e
                }
                val valid = epoch == endDecisionEpoch && player.currentMediaItem?.mediaId == mediaId &&
                    player.currentMediaItemIndex == index && segmentTracker.activeSegment(player.currentPosition) == decision.segment &&
                    player.hasNextMediaItem() && !_uiState.value.showStillWatching &&
                    player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED
                when (endOfItem.afterOutroWait(valid, player.isPlaying, SystemClock.elapsedRealtime())) {
                    EndOfItemSteps.OutroWait.Ignore -> return segmentTracker.retryAutoSkip(decision)
                    EndOfItemSteps.OutroWait.SleepTimerStops -> {
                        clearSegment()
                        if (!sleepTimer.holdsAutoPlay) fireSleepTimer() else player.pause()
                        return
                    }
                    EndOfItemSteps.OutroWait.UpdateCard -> Unit
                }
                when (val next = endOfItem.afterOutroUpNext(updateUpNext(autoPlay), mediaId, autoPlay)) {
                    AfterOutroUpNext.CountdownTakesOver -> clearSegment()
                    AfterOutroUpNext.AdvanceHandled -> Unit
                    is AfterOutroUpNext.Skip -> skipTo(next.target)
                    AfterOutroUpNext.AdvanceThroughPolicy -> {
                        clearSegment()
                        advanceOrAskStillWatching()
                    }
                }
            }
            is OutroSkip.Skip -> {
                Timber.tag("SegmentInfo").d("Skipping %s", decision.segment)
                skipTo(step.target)
            }
        }
    }

    /**
     * True if at least one segment type is set to skip or ask; used by the activity to decide
     * whether to start the per-second segment poller.
     */
    fun shouldPollSegments(): Boolean = segmentTracker.isActive

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        engineChange.invalidate()
        stillWatchingPrompt.invalidate()
        endDecisionEpoch++
        val segmentEpoch = ++segmentLoadEpoch
        deferredWork = null
        segmentTracker.setSegments(emptyList())
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        updateItemDuration()
        // CE (#619): the delay is the item's. A reload of the same item (quality or transcode
        // audio switch, reconnect) also lands here and keeps it.
        if (mediaItem?.mediaId != subtitleDelayItemId) {
            // The delay first: the new item's periods read it with the id on another thread.
            setSubtitleDelay(0)
            subtitleDelayItemId = mediaItem?.mediaId
        }
        clearSubtitleCues()
        displayRefreshRateManager.onMediaItemTransition()
        clearDisplayRateLog()
        // CE (#450): another item: no reload of the one that lost its connection.
        if (networkRecovery.isWaiting) endNetworkWait()
        savedStateHandle["mediaItemIndex"] = player.currentMediaItemIndex

        // Report the departed item stopped.
        val newId = mediaItem?.mediaId?.takeIf { it.isNotEmpty() }?.toItemId()
        trackPreferences.onItemTransition(mediaItem?.mediaId)
        deviceSubtitles.onItemTransition(newId)
        // CE (#853): the same stream with another subtitle file is no new start.
        val transition =
            if (playlistSwap.reportsTransition()) playbackReporter.onItemTransition(newId) else null
        // Protect the open file from Smart Downloads until releasePlayer.
        playbackEvents.onPlaying(newId)
        if (sleepTimer.onItemChanged(mediaItem?.mediaId)) updateSleepTimerState()

        viewModelScope.launch {
            if (segmentEpoch != segmentLoadEpoch || newId == null || player.currentMediaItem?.mediaId != mediaItem?.mediaId) return@launch
            try {
                items
                    .first { it.itemId == newId }
                    .let { item ->
                        // CE (#452): the series name is a line of its own above this.
                        val itemTitle = playerTitle(item)
                        _uiState.update {
                            it.copy(
                                currentItemId = item.itemId,
                                currentItemTitle = itemTitle.title,
                                currentItemSeriesName = itemTitle.seriesName,
                                currentItem = item,
                                currentSegment = null,
                                currentSegments = emptyList(),
                                currentChapters = item.chapters,
                                fileLoaded = false,
                            )
                        }

                        playlistManager.setCurrentMediaItemIndex(item.itemId)
                        followNetworkQuality(item)

                        // CE (#657): schedule deferred work before waiting for the stop report.
                        deferredWork = item
                        if (player.playbackState == ExoPlayer.STATE_READY) {
                            runDeferredWork()
                        }

                        // Keep the old stop ahead of the new start.
                        transition?.stopJob?.join()
                        // CE (#601, #890): report only the still-owned stream when ready.
                        transition?.let {
                            playbackReporter.onTransitionHandled(
                                item.toReportedStream(),
                                ready = player.playbackState == ExoPlayer.STATE_READY,
                                reportedPlayer,
                                it,
                            )
                        }

                        if (segmentsOnSeekBar || shouldPollSegments()) {
                            getSegments(item.itemId, segmentEpoch)
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    /** The item whose trickplay and neighbour queueing wait for the first ready state. */
    private var deferredWork: PlayerItem? = null

    private val neighbourLoader = NeighbourLoader(playlistManager)

    /** [items] and the player's playlist, which [neighbourLoader] adds to together. */
    private val neighbourPlaylist =
        object : NeighbourLoader.Playlist {
            override fun itemIds(): List<ItemId> = items.map { it.itemId }

            override fun insert(index: Int, item: PlayerItem) {
                items = items.toMutableList().apply { add(index, item) }
                player.addMediaItem(index, item.toMediaItem())
            }
        }

    /** Runs the work [onMediaItemTransition] left for the ready state, once per item. */
    private fun runDeferredWork() {
        val item = deferredWork ?: return
        if (item.itemId.asString() != player.currentMediaItem?.mediaId) return
        deferredWork = null
        val epoch = segmentLoadEpoch
        val generation = playlistManager.queueGeneration
        val session = mediaSession ?: return
        val engine = player
        fun owns() = mediaSession === session && player === engine && playlistManager.queueGeneration == generation

        viewModelScope.launch {
            if (!owns() || epoch != segmentLoadEpoch) return@launch
            try {
                if (playerSettings.trickplay) {
                    getTrickplay(item)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }

            try {
                neighbourLoader.load(item.itemId, neighbourPlaylist, generation, ::owns)
                if (!owns()) return@launch
                _queue.value = playlistManager.upcomingItems()
                Timber.tag("PlayerItems").d(items.map { it.indexNumber }.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    /** CE (#477): remember the last play intent to distinguish a repeated end report. */
    private var lastPlayWhenReady = true
    private var endDecisionEpoch = 0L
    private var segmentLoadEpoch = 0L // Item transitions/release only, not pause or seek.

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        val wasPlayWhenReady = lastPlayWhenReady
        lastPlayWhenReady = playWhenReady
        if (playWhenReady) {
            engineChange.invalidate()
            stillWatchingPrompt.invalidate()
        }
        if (wasPlayWhenReady != playWhenReady) endDecisionEpoch++
        if (isNewEndOfItemReport(wasPlayWhenReady, playWhenReady, reason, player.playbackState)) {
            val epoch = endDecisionEpoch
            val mediaId = player.currentMediaItem?.mediaId
            viewModelScope.launch(Dispatchers.Main) {
                if (epoch != endDecisionEpoch || player.playWhenReady) return@launch
                refreshPlayingSnapshot()
                when (val step = endOfItem.atEnd(mediaId, player.hasNextMediaItem(), SystemClock.elapsedRealtime())) {
                    // CE (#298): stay paused on the last frame with the player open; play goes on
                    // from here. Already paused by the end of the item, so the pause in
                    // fireSleepTimer changes nothing and is not reported by itself (#674).
                    is AtEnd.SleepTimerStops -> stopAtSleepTimerEnd(step.endedItemId)
                    AtEnd.EndWithoutAdvancing -> endItemWithoutAdvancing()
                    // A late preference cannot act on a seeked, replayed or replaced item.
                    is AtEnd.NeedsAutoPlay -> {
                        val autoPlay = autoPlayNext.await()
                        val itemId = player.currentMediaItem?.mediaId
                        val valid = epoch == endDecisionEpoch && !player.playWhenReady
                        when (endOfItem.afterAutoPlay(step.endedItemId, itemId, autoPlay, valid, SystemClock.elapsedRealtime())) {
                            AfterAutoPlay.ItemLeft -> Unit
                            AfterAutoPlay.SleepTimerStops -> stopAtSleepTimerEnd(step.endedItemId)
                            AfterAutoPlay.EndWithoutAdvancing -> endItemWithoutAdvancing()
                            AfterAutoPlay.GoOn -> advanceOrAskStillWatching(endedItemId = step.endedItemId)
                        }
                    }
                    // The last item ends the playlist (STATE_ENDED → NavigateBack) and reports the
                    // stop on release, whatever autoplay says.
                    AtEnd.LastItem -> autoAdvanceToNextItem()
                }
            }
        } else {
            // CE (#674): a pause or a resume (by the user, the notification, a headset, the sleep
            // timer or a lost audio focus) reaches the server now instead of at the next 5 s
            // tick. A pause in the background had no tick at all. Not on buffering: playWhenReady
            // does not change there. The end of an item is left to the branch above, which
            // reports it itself (a stop, an advance or the sleep timer's pause).
            updatePlaybackProgress()
        }
    }

    /**
     * The automatic move to the next item, at the end of an item or when the "Up next" countdown
     * runs out during an outro (#272): advance, or ask "Are you still watching?" first.
     */
    private fun advanceOrAskStillWatching(endedItemId: String? = null) {
        if (stillWatchingPrompt.hasActive) return
        val now = SystemClock.elapsedRealtime()
        when (val step = endOfItem.advance(player.hasNextMediaItem(), now)) {
            Advance.SleepTimerStops -> {
                if (endedItemId != null) stopAtSleepTimerEnd(endedItemId)
                else if (!sleepTimer.holdsAutoPlay) fireSleepTimer()
                else player.pause()
            }
            // Paused on the finished item (or, after the "Up next" countdown, in its outro), so no
            // transition happens yet. Report the stop now so the server knows the item finished,
            // and clear the snapshot so the transition after the prompt (confirm, or the user
            // pressing play or next after dismissing it) does not report it again.
            is Advance.AskStillWatching -> {
                stillWatchingPrompt.open(step.promptEndsAtMs) {
                    player.pause()
                    refreshPlayingSnapshotMovingOn()
                    playbackReporter.takePlaying()?.let { playbackReporter.reportStopped(it) }
                }
            }
            // On the last item the seek does nothing and the player ends (STATE_ENDED).
            Advance.Next -> autoAdvanceToNextItem()
        }
    }

    /**
     * CE (#272): show, count down or hide the "Up next" card for the current position. Only for an
     * episode with a next item, and never when the end of the item belongs to the sleep timer or to
     * the still-watching prompt (which wins over the countdown).
     */
    private fun updateUpNext(autoPlay: Boolean): UpNextDecision {
        val mediaId = player.currentMediaItem?.mediaId
        val current = currentPlayerItem()
        val next = current?.let { items.getOrNull(items.indexOf(it) + 1) }
        val duration = player.duration.takeIf { it != C.TIME_UNSET }
        val state = player.playbackState
        val facts =
            UpNextFacts(
                itemId = mediaId,
                isEpisode =
                    current != null && (current.seriesId != null || current.indexNumber != null),
                nextInQueue = next != null,
                hasNextItem = player.hasNextMediaItem(),
                idleOrEnded = state == Player.STATE_IDLE || state == Player.STATE_ENDED,
                stillWatchingShown = _uiState.value.showStillWatching,
                positionMs = player.currentPosition,
                durationMs = duration,
                outroStartMs = segmentTracker.closingOutroStartMs(duration ?: 0L, hasNextItem = true),
                speed = playbackSpeed,
                cardTurnedOn = playerSettings.upNextCard,
                isPlaying = player.isPlaying,
            )
        val decision = endOfItem.upNext(facts, autoPlay, SystemClock.elapsedRealtime())
        when (decision) {
            UpNextDecision.Hidden -> _upNext.value = null
            is UpNextDecision.Show ->
                if (next != null) {
                    _upNext.value =
                        UpNextState(
                            itemId = next.itemId,
                            title = next.name,
                            episodeLabel = episodeLabel(next),
                            imageUri = next.artworkUri?.let { resolveArtworkUri(it) },
                            secondsLeft = decision.secondsLeft,
                            fractionLeft = decision.fractionLeft,
                        )
                }
            UpNextDecision.Advance -> {
                Timber.d("Up next countdown ended, advancing")
                _upNext.value = null
                advanceOrAskStillWatching()
            }
        }
        return decision
    }

    /** CE (#272): "Play now" on the "Up next" card. */
    fun playUpNextNow() {
        markUserInteraction()
        _upNext.value = null
        if (!player.hasNextMediaItem()) return
        // Exact position for the stop report onMediaItemTransition sends for this item.
        refreshPlayingSnapshotMovingOn()
        player.seekToNextMediaItem()
        player.play()
    }

    /**
     * CE (#272): "Cancel" on the "Up next" card. The item plays to its end and the player stops
     * there, as with autoplay off; the next item plays as usual.
     */
    fun cancelUpNext() {
        markUserInteraction()
        upNextCountdown.cancel(player.currentMediaItem?.mediaId)
        _upNext.value = null
    }

    /**
     * Advance to the next item as part of automatic playback (end-of-item auto-advance or a
     * confirmed still-watching prompt). Arms [pendingAutoAdvanceSeek] so the resulting
     * DISCONTINUITY_REASON_SEEK is not mistaken for a user interaction. The flag is only set when a
     * next item actually exists — otherwise seekToNextMediaItem() is a no-op that fires no
     * discontinuity, and the flag would leak onto the next genuine user seek.
     */
    private fun autoAdvanceToNextItem() {
        // Exact position for the stop report onMediaItemTransition sends for the item being left.
        if (player.hasNextMediaItem()) {
            refreshPlayingSnapshotMovingOn()
            pendingAutoAdvanceSeek = true
        } else {
            refreshPlayingSnapshot()
        }
        player.seekToNextMediaItem()
        player.play()
    }

    /**
     * End the current item without moving on, because autoplay is off: report the stop for it and
     * close the player, the same way it closes after the last item. Used at the end of an item and
     * for an automatic skip of an outro that runs to the end. The still-watching prompt is not
     * shown, since nothing plays on.
     *
     * Clearing [PlaybackReporter.playing] keeps [releasePlayer] (and [updatePlaybackProgress]) from
     * reporting the item again when the player closes. It also makes this a no-op if called again
     * for the same item, e.g. by the next segment poll while the player is closing.
     */
    private fun endItemWithoutAdvancing() {
        refreshPlayingSnapshot()
        val finished = playbackReporter.takePlaying() ?: return
        Timber.d("Autoplay off — not advancing past ${finished.itemId}")
        // Already paused at the end of an item; this stops an outro that is still playing.
        player.pause()
        playbackReporter.reportStopped(finished)
        eventsChannel.trySend(PlayerEvents.NavigateBack)
    }

    /** Consume only the active, timely decision. A due sleep timer takes precedence. */
    fun acknowledgeStillWatching(promptId: String) {
        val now = stillWatchingPrompt.confirm(promptId) ?: return
        when (endOfItem.confirmStillWatching(player.hasNextMediaItem(), now)) {
            EndOfItemSteps.Confirmation.FireSleepTimer -> fireSleepTimer()
            EndOfItemSteps.Confirmation.SleepTimerStops -> stopAtSleepTimerEnd(player.currentMediaItem?.mediaId)
            EndOfItemSteps.Confirmation.Next -> autoAdvanceToNextItem()
            EndOfItemSteps.Confirmation.Stay -> Unit
        }
    }

    fun dismissStillWatching(promptId: String) = stillWatchingPrompt.dismiss(promptId)

    /** CE (#298): set the sleep timer, from now, or turn it off with [SleepTimerOption.Off]. */
    fun setSleepTimer(option: SleepTimerOption) {
        markUserInteraction()
        Timber.d("Sleep timer set to $option")
        sleepTimer.set(option, SystemClock.elapsedRealtime(), player.currentMediaItem?.mediaId)
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        updateSleepTimerState()
        if (option == SleepTimerOption.Off) return
        sleepTimerJob = viewModelScope.launch {
            while (sleepTimer.option != SleepTimerOption.Off) {
                if (sleepTimer.isDue(SystemClock.elapsedRealtime())) {
                    fireSleepTimer()
                    break
                }
                updateSleepTimerState()
                delay(SLEEP_TIMER_TICK_MS)
            }
        }
    }

    private fun updateSleepTimerState() {
        val option = sleepTimer.option
        val remainingMs =
            sleepTimer.remainingMs(SystemClock.elapsedRealtime())
                ?: if (option == SleepTimerOption.EndOfItem) {
                    val duration = player.duration
                    if (duration == C.TIME_UNSET || duration <= 0) {
                        null
                    } else {
                        ((duration - player.currentPosition).coerceAtLeast(0L) /
                                playbackSpeed.coerceAtLeast(0.1f))
                            .toLong()
                    }
                } else {
                    null
                }
        _sleepTimerState.value = SleepTimerState(option, remainingMs)
    }

    /**
     * The sleep timer went off: pause, and hold autoplay until the user resumes. The player stays
     * open on the paused item. The pause is reported by [onPlayWhenReadyChanged] (#674); at the end
     * of an item, where the player is paused already, its caller reports it.
     */
    private fun fireSleepTimer() {
        stillWatchingPrompt.invalidate()
        Timber.d("Sleep timer fired, pausing")
        sleepTimer.fire()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        player.pause()
        updateSleepTimerState()
        eventsChannel.trySend(PlayerEvents.SleepTimerFired)
    }

    private fun stopAtSleepTimerEnd(endedItemId: String?) {
        sleepTimerEndedItemId = endedItemId
        if (!sleepTimer.holdsAutoPlay) fireSleepTimer()
        else player.pause()
        updatePlaybackProgress()
    }

    /**
     * Play was pressed after the sleep timer stopped at the end of [endedItemId]: go on to the next
     * item, as autoplay would have. ExoPlayer does that by itself when play is pressed at the end
     * of an item; mpv stays on the last frame. A user who seeked back first just plays on.
     */
    private fun continueAfterSleepTimerEnd(endedItemId: String) {
        sleepTimerEndedItemId = null
        viewModelScope.launch(Dispatchers.Main) {
            val advance =
                endOfItem.resumeAfterSleepTimer(
                    endedItemId = endedItemId,
                    itemId = player.currentMediaItem?.mediaId,
                    positionMs = player.currentPosition,
                    durationMs = player.duration.takeIf { it != C.TIME_UNSET },
                    hasNextItem = player.hasNextMediaItem(),
                )
            if (advance) autoAdvanceToNextItem()
        }
    }

    /**
     * Reset the still-watching counters. Call from every user-driven action — touches, gestures,
     * button presses, dialog choices.
     */
    fun markUserInteraction() {
        engineChange.invalidate()
        stillWatchingTracker.onUserInteraction(nowMs = SystemClock.elapsedRealtime())
    }

    /**
     * CE (#764): zooms the picture to fill the screen, or back to fit.
     *
     * @return `false` when the engine leaves the zoom to the view (the `PlayerView` resize mode).
     */
    fun setZoomMode(enabled: Boolean): Boolean = enginePlayer.setZoomMode(enabled)

    private fun tryEngineChange(error: PlaybackException): Boolean {
        if (!device.isDebuggable || navigation.isActive) return false
        val item = currentPlayerItem() ?: return false
        val session = mediaSession ?: return false
        val original = player
        val replacement = engines[PlayerEngineId.MPV] ?: return false
        return engineChange.start(error, engineOwner, item, session, replacement, engineConfig(),
            subtitleDelayMs, playlistManager, playbackCallbacks, playbackSurface, mediaSessions,
            stillCurrent = { !navigation.isActive && mediaSession === session && player === original && items.singleOrNull() === item },
            buildItem = { it.buildPlaybackMediaItem(it.artworkUri?.let(::resolveArtworkUri), emptyList()) },
            refresh = { next ->
                streamSwitches.onQueueReplaced(next.streamCap)
                items = listOf(next)
                deferredWork = null
                playbackReporter.onStreamQueued(next.toReportedStream())
                playbackReporter.onStreamReplaced(next.toReportedStream())
                clearSubtitleCues()
                _tracksVersion.value++
                _uiState.update { it.copy(currentItem = next, fileLoaded = true) }
                playWhenReady = false
                onPlaybackStateChanged(Player.STATE_READY)
            },
            closeSession = { releasePlayer(); eventsChannel.trySend(PlayerEvents.NavigateBack) },
            failed = { eventsChannel.trySend(PlayerEvents.PlayerError.fromPlayer(error, player.currentMediaItem)) },
        )
    }

    override fun onPlayerError(error: PlaybackException) {
        stillWatchingPrompt.invalidate()
        endDecisionEpoch++
        displayRefreshRateManager.reset()
        clearDisplayRateLog()
        Timber.e(error, "Player error: ${error.errorCodeName}")
        if (enginePlayer.onPlayerError(error)) {
            // Preserve item, position and play intent (#924).
            Timber.w("The engine can recover from the error, preparing again")
            player.prepare()
            return
        }
        if (tryEngineChange(error)) return
        // CE (#450): a lost connection waits for the network and loads again by itself.
        val mediaId = player.currentMediaItem?.mediaId
        val canPrepare = player.isCommandAvailable(Player.COMMAND_PREPARE)
        when (networkRecovery.onError(error.errorCode, mediaId, canPrepare)) {
            NetworkRecovery.OnError.WAIT -> {
                Timber.w("Connection lost, waiting for the network")
                lastNetworkError = error
                waitForNetwork()
                eventsChannel.trySend(
                    PlayerEvents.PlayerError(
                        error,
                        nothingLoaded = false,
                        waitingForNetwork = true,
                    ),
                )
                return
            }
            NetworkRecovery.OnError.KEEP_WAITING -> {
                lastNetworkError = error
                return
            }
            NetworkRecovery.OnError.GIVE_UP -> {
                Timber.w("The network did not come back in time, giving up")
                endNetworkWait()
            }
            NetworkRecovery.OnError.SHOW_ERROR -> endNetworkWait()
        }
        eventsChannel.trySend(PlayerEvents.PlayerError.fromPlayer(error, player.currentMediaItem))
    }

    /**
     * CE (#450): show the waiting state and load again when a network with internet access comes
     * back ([NetworkSignals.internetNetworkAvailable]) and every
     * [NetworkRecovery.RETRY_INTERVAL_MS] while one is up. The callback is registered only while
     * waiting.
     */
    private fun waitForNetwork() {
        _uiState.update { it.copy(waitingForNetwork = true) }
        if (networkWatchJob?.isActive != true) {
            // Ends at once when the system refuses the callback: the timer below still retries.
            networkWatchJob = viewModelScope.launch {
                networkSignals.internetNetworkAvailable().collect {
                    retryAfterNetworkLoss(onlyWhenOnline = false)
                }
            }
        }
        if (networkRetryJob == null) {
            networkRetryJob = viewModelScope.launch {
                while (true) {
                    delay(NetworkRecovery.RETRY_INTERVAL_MS)
                    retryAfterNetworkLoss(onlyWhenOnline = true)
                }
            }
        }
    }

    private fun retryAfterNetworkLoss(onlyWhenOnline: Boolean) {
        val ready = player.playbackState == Player.STATE_IDLE &&
            player.isCommandAvailable(Player.COMMAND_PREPARE) && (!onlyWhenOnline || connectivity.isOnline())
        when (networkRecovery.check(player.currentMediaItem?.mediaId, readyToRetry = ready)) {
            NetworkRecovery.Check.WAIT -> Unit
            NetworkRecovery.Check.RETRY -> {
                // Keeps the position, and playWhenReady: paused while waiting stays paused.
                Timber.d("Loading again after the connection was lost")
                player.prepare()
            }
            NetworkRecovery.Check.GIVE_UP -> {
                Timber.w("The network did not come back in time, giving up")
                val error = lastNetworkError
                endNetworkWait()
                error?.let {
                    eventsChannel.trySend(
                        PlayerEvents.PlayerError.fromPlayer(it, player.currentMediaItem),
                    )
                }
            }
            NetworkRecovery.Check.STOPPED -> endNetworkWait()
        }
    }

    /** CE (#450): stop waiting for the network: unregister, stop the timer, hide the state. */
    private fun endNetworkWait() {
        networkRecovery.stop()
        lastNetworkError = null
        networkRetryJob?.cancel()
        networkRetryJob = null
        networkWatchJob?.cancel()
        networkWatchJob = null
        if (_uiState.value.waitingForNetwork) {
            _uiState.update { it.copy(waitingForNetwork = false) }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        updateItemDuration()
    }

    override fun onPlaybackStateChanged(state: Int) {
        updateItemDuration()
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                endDecisionEpoch++
                stillWatchingPrompt.invalidate()
                stateString = "ExoPlayer.STATE_IDLE      -"
                displayRefreshRateManager.reset()
                clearDisplayRateLog()
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                handleDisplayRefreshRate(player.currentTracks)
                // CE (#450): loaded again after the connection was lost.
                if (networkRecovery.isWaiting) endNetworkWait()
                // CE (#619): mpv sets sub-delay back to 0 whenever it loads a file, also a reload
                // of the same item that keeps the delay: its engine sets it again.
                enginePlayer.onItemReady()
                _uiState.update { it.copy(fileLoaded = true) }
                // CE (#601): the item loaded, so its start report is due.
                playbackReporter.onItemReady()?.let { item ->
                    viewModelScope.launch {
                        playbackReporter.sendPlaybackStart(item, reportedPlayer)
                    }
                }
                runDeferredWork()
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                displayRefreshRateManager.reset()
                clearDisplayRateLog()
                eventsChannel.trySend(PlayerEvents.NavigateBack)
            }
        }
        Timber.d("Changed player state to $stateString")
    }

    private fun handleDisplayRefreshRate(tracks: Tracks) {
        val evidence = readDisplayEvidence(player, tracks)
        if (evidence == null) displayRefreshRateManager.reset()
        else displayRefreshRateManager.reconcileVideo(evidence.frameRate, evidence.resolution)
        val frameRate = evidence?.frameRate
        if (frameRate == null) clearDisplayRateLog() else logDisplayRefreshRate(frameRate)
    }

    /**
     * Logs the video frame rate against the display's refresh rate, now and once the OS has had
     * time to follow the surface's frame rate hint. Device tests grep this line (see
     * `docs/mpv-checklist.md`): a 120Hz phone that still reads 120Hz five seconds into a 24fps
     * video is #338 again.
     */
    private fun logDisplayRefreshRate(frameRate: Float) {
        if (frameRate == loggedDisplayFrameRate) return
        val before = displayRefreshRateManager.describeDisplay() ?: return
        clearDisplayRateLog()
        loggedDisplayFrameRate = frameRate
        Timber.i("Video ${frameRate}fps, display $before")
        displayRateLogJob = viewModelScope.launch {
            delay(DISPLAY_RATE_LOG_DELAY_MS)
            val after = displayRefreshRateManager.describeDisplay() ?: return@launch
            Timber.i(
                "Video ${frameRate}fps, display $after after ${DISPLAY_RATE_LOG_DELAY_MS / 1000}s",
            )
        }
    }

    private fun clearDisplayRateLog() {
        displayRateLogJob?.cancel()
        displayRateLogJob = null
        loggedDisplayFrameRate = null
    }

    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
        handleDisplayRefreshRate(player.currentTracks)
    }

    override fun onCleared() {
        super.onCleared()
        Timber.d("Clearing Player ViewModel")
        displayRefreshRateManager.detachWindow()
        clearDisplayRateLog()
        releasePlayer()
        deviceSubtitles.close()
        playbackLog.end()
    }

    private fun currentPlayerItem(): PlayerItem? = items.firstOrNull {
        it.itemId.asString() == player.currentMediaItem?.mediaId
    }

    private fun supportedGroups(trackType: @C.TrackType Int) =
        player.currentTracks.groups.filter { it.type == trackType && it.isSupported }

    /** The audio track playing now, as the matcher describes it, or null when it has no name. */
    private fun selectedAudioChoice(): StoredChoice? {
        val groups = supportedGroups(C.TRACK_TYPE_AUDIO)
        return seriesTrackChoice(
            playerCandidates(C.TRACK_TYPE_AUDIO),
            groups.indexOfFirst { it.isSelected },
        )
    }

    private fun playerCandidates(trackType: @C.TrackType Int): List<TrackCandidate> =
        supportedGroups(trackType).map {
            val format = it.mediaTrackGroup.getFormat(0)
            TrackCandidate(format.language, format.label)
        }

    /** Remembers the track at [index] of [candidates], picked by hand: see [TrackPreferences]. */
    private fun rememberTrackChoice(
        trackType: @C.TrackType Int,
        index: Int,
        candidates: List<TrackCandidate> = playerCandidates(trackType),
    ) {
        val item = currentPlayerItem() ?: return
        val kind = trackKindOf(trackType) ?: return
        trackPreferences.remember(item.tracked(), kind, candidates, index)
    }

    private fun PlayerItem.tracked() = TrackedItem(itemId, seriesId, originalAudioLanguage)

    override fun onTracksChanged(tracks: Tracks) {
        engineChange.invalidate()
        handleDisplayRefreshRate(tracks)
        onTextTrackMaybeChanged()
        _tracksVersion.value++
        val selectableTracks =
            tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }
        val itemId = player.currentMediaItem?.mediaId
        if (selectableTracks == 0 || itemId == null) return
        val choice =
            trackPreferences.onTracks(itemId, selectableTracks, currentPlayerItem()?.tracked())
                ?: return deviceSubtitles.onTracks()

        // Back to the global behaviour first, so a choice made in an earlier episode or series does
        // not carry over.
        var parameters = player.trackSelectionParameters.buildUpon()
        for (trackType in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
            parameters =
                parameters.clearOverridesOfType(trackType).setTrackTypeDisabled(trackType, false)
        }
        val reset = parameters.build()
        if (choice !is TracksChoice.Apply) {
            player.trackSelectionParameters = reset
            return deviceSubtitles.onTracks()
        }
        // Normally read while the item buffered (#296): then the choice goes in with the reset, as
        // one track selection before the first frame, and nothing switches or rebuffers after it.
        // Otherwise reset now and apply the choice once it is read.
        val ready = choice.ready
        if (!ready) player.trackSelectionParameters = reset
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val picks = choice.picks()
            if (!choice.isCurrent || player.currentMediaItem?.mediaId != itemId) return@launch

            var applied = (if (ready) reset else player.trackSelectionParameters).buildUpon()
            for (selection in trackSelections(picks) { playerCandidates(it.trackType) }) {
                val trackType = selection.kind.trackType
                applied =
                    when (selection) {
                        is TrackSelection.Off -> applied.setTrackTypeDisabled(trackType, true)
                        is TrackSelection.Select ->
                            applied
                                .setOverrideForType(
                                    TrackSelectionOverride(
                                        supportedGroups(trackType)[selection.index].mediaTrackGroup,
                                        0,
                                    ),
                                )
                                .setTrackTypeDisabled(trackType, false)
                    }
            }
            player.trackSelectionParameters = applied.build()
            deviceSubtitles.onTracks()
        }
    }

    /**
     * CE (#619): forgets the cues once another subtitle track plays (or none), whoever switched it:
     * the sync sheet must not offer one track's lines for another. The new track's cues are loaded
     * when the sheet asks for them, not on every item.
     */
    private fun onTextTrackMaybeChanged() {
        val index = supportedGroups(C.TRACK_TYPE_TEXT).indexOfFirst { it.isSelected }
        val key = textTrackFormat(index)?.let { cueKey(index, it) }
        if (key == selectedTextCueKey) return
        selectedTextCueKey = key
        // The sheet may have asked for the new track before the player switched to it.
        if (key == null || key != loadedCueKey) clearSubtitleCues()
    }

    override fun onCues(cueGroup: CueGroup) {
        val cues = cueGroup.cues
        if (cues.isNotEmpty()) {
            // The cue shows the delay later than the track has it. The sheet sets the delay
            // from the track's own times, like those of a parsed file, so take the delay off.
            val currentPos = (player.currentPosition - subtitleDelayMs).coerceAtLeast(0L)
            var addedAny = false
            for (cue in cues) {
                val text = cue.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    synchronized(_observedLiveCues) {
                        if (
                            _observedLiveCues.none {
                                it.text == text && abs(it.startTimeMs - currentPos) < 2000L
                            }
                        ) {
                            _observedLiveCues.add(
                                SubtitleSyncCue(startTimeMs = currentPos, text = text),
                            )
                            if (_observedLiveCues.size > 100) {
                                _observedLiveCues.removeAt(0)
                            }
                            addedAny = true
                        }
                    }
                }
            }
            if (addedAny && _currentTrackCues.value.isEmpty()) {
                _liveTrackCues.value =
                    synchronized(_observedLiveCues) { _observedLiveCues.toList() }
            }
        }
    }

    /**
     * CE (#596): the file's audio streams when [trackType] is audio and the server transcodes the
     * playing item, or null: then the player's own tracks are the ones to list and select.
     */
    private fun transcodeAudioTracks(trackType: @C.TrackType Int): List<ServerAudioTrack>? =
        currentPlayerItem()
            ?.takeIf { trackType == C.TRACK_TYPE_AUDIO && it.isTranscoded }
            ?.audioTracks
            ?.takeIf { it.isNotEmpty() }

    /**
     * CE (#596): what the track dialog of [trackType] lists, for [switchToTrack] to pick from by
     * position. The player's tracks, except for audio while the server transcodes: that stream
     * carries one track, so the file's audio streams are listed instead.
     */
    fun trackChoices(trackType: @C.TrackType Int): TrackChoices {
        val audioTracks = transcodeAudioTracks(trackType)
        if (audioTracks != null) {
            val off = C.TRACK_TYPE_AUDIO in player.trackSelectionParameters.disabledTrackTypes
            val playing = currentPlayerItem()?.audioStreamIndex
            return TrackChoices(
                names = audioTracks.getTrackNames(texts.forcedTrack),
                selected = if (off) -1 else audioTracks.indexOfFirst { it.index == playing },
            )
        }
        val groups = supportedGroups(trackType)
        return TrackChoices(
            names = groups.getTrackNames(texts.forcedTrack).toList(),
            selected = groups.indexOfFirst { it.isSelected },
        )
    }

    /** Selects the track at [index] of [trackChoices]; -1 turns the track type off. */
    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        markUserInteraction()
        val audioTracks = transcodeAudioTracks(trackType)
        if (index != -1 && audioTracks != null) {
            switchTranscodeAudio(audioTracks, index)
            return
        }
        if (!player.selectTrackAtIndex(trackType, index)) return
        // CE (#853): a file from the device is no choice the next episode can match.
        if (deviceSubtitles.onPicked(trackType, index)) trackPreferences.deviceSubtitlePicked()
        else rememberTrackChoice(trackType, index)
    }

    /** CE (#853): adds the subtitle file at [uri], picked on the device, to the playing item. */
    fun loadDeviceSubtitle(uri: String, preferTurkishLegacy: Boolean = false) = deviceSubtitles.load(uri, preferTurkishLegacy)

    val deviceSubtitlePickerPending: Boolean get() = deviceSubtitles.pickerPending

    fun beginDeviceSubtitlePicker(preferTurkishLegacy: Boolean = false): Boolean = deviceSubtitles.beginPicker(preferTurkishLegacy)

    fun finishDeviceSubtitlePicker(uri: String?) = deviceSubtitles.finishPicker(uri)

    /**
     * CE (#596): plays the audio stream at [index] of [audioTracks] while the server transcodes.
     * The transcode carries one track, so the server is asked for a new stream with the picked one,
     * and the queue is reloaded at the same position, as on a quality switch.
     */
    private fun switchTranscodeAudio(audioTracks: List<ServerAudioTrack>, index: Int) {
        val item = currentPlayerItem() ?: return
        val track = audioTracks.getOrNull(index) ?: return
        // "None" turns the stream's one track off in the player: any pick turns it on again.
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
        rememberTrackChoice(
            C.TRACK_TYPE_AUDIO,
            index,
            audioTracks.map { TrackCandidate(it.language, it.title) },
        )
        // CE (#726): one switch at a time, see StreamSwitches. An episode's pick is saved for its
        // series: once it is written, the other queued episodes are requested with it as well.
        streamSwitches.selectAudio(item.itemId, track.index, item.audioStreamIndex) {
            trackPreferences.awaitSaved(item.tracked())
        }
    }

    /**
     * Swaps the whole queue for [rebuilt], the same items with new streams, keeping the item, the
     * position and the pause state, unless every stream is the one that plays already and no
     * [subtitlesChanged] (CE #853: a file from the device). [rebuilt] comes from StreamSwitches'
     * `rebuildQueue` with no suspension since, so it is in the order the player's current index
     * counts (#721).
     */
    private fun swapInQueue(rebuilt: List<PlayerItem>, subtitlesChanged: Boolean = false) {
        engineChange.invalidate()
        // Identical streams without subtitle changes need no reload.
        val sameStreams = rebuilt.map { it.mediaSourceUri } == items.map { it.mediaSourceUri }
        items = rebuilt
        if (sameStreams && !subtitlesChanged) return
        endDecisionEpoch++ // mpv may reload the same ID without a media transition.
        val playWhenReady = player.playWhenReady
        trackPreferences.tracksReplaced()
        playlistSwap.replace(player, rebuilt.map { it.toMediaItem() }, sameStreams)
        // CE (#870): the playing item's new stream owes a start. ExoPlayer reports the new playlist
        // as a transition to the same item, and onMediaItemTransition sees to it; mpv reports none.
        if (!sameStreams && !enginePlayer.transitionsOnReplacedPlaylist) {
            currentPlayerItem()?.toReportedStream()?.let(playbackReporter::onStreamReplaced)
        }
        player.prepare()
        // Keep playing (or paused) as before, whatever the player does with the flag on a new
        // playlist: mpv used to clear it, so the button showed Play while it played (#305).
        player.playWhenReady = playWhenReady
    }

    fun selectSpeed(speed: Float) {
        markUserInteraction()
        player.setPlaybackSpeed(speed)
        playbackSpeed = speed
    }

    /**
     * Change the max streaming bitrate (0 = original quality) and switch the running stream over to
     * it. Every queued item's sources are re-resolved under the new cap — the server answers with a
     * transcode URL for files above it — and the whole queue is swapped in place, preserving
     * position and pause state. Works on both backends: ExoPlayer and mpv share the
     * setMediaItems(items, index, position) + prepare() reload path.
     *
     * The playlist rebuild is done here explicitly instead of relying on onMediaItemTransition: mpv
     * only emits a transition when the media *id* changes, which it does not on an in-place quality
     * switch. PlaylistManager's cache entries are replaced by recreatePlayerItem, so when ExoPlayer
     * does fire the transition its prev/next re-add finds the items already queued and adds
     * nothing.
     */
    fun selectMaxBitrate(bitrate: Int) {
        markUserInteraction()
        // CE (#726): one switch at a time, see StreamSwitches. CE (#837): stored for the network
        // in use.
        streamSwitches.selectBitrate(bitrate)
    }

    /**
     * CE (#1016): what plays now, for the line in the quality dialog: the item in the player with
     * the video size the engine decodes. Null before an item plays.
     */
    fun nowPlaying(): NowPlaying? {
        val item = currentPlayerItem() ?: return null
        val size = player.videoSize
        return NowPlaying.of(item, size.width, size.height)
    }

    /**
     * CE (#837): the item the player moved on to plays at the quality of the network in use now
     * (StreamSwitches.itemPlays asks for the queue again when the network changed since).
     */
    private fun followNetworkQuality(item: PlayerItem) {
        val now = streamSwitches.itemPlays(item.itemId, item.streamCap) ?: return
        Timber.i(
            "Network quality changed from %d to %d: asking for the queue again",
            item.streamCap,
            now,
        )
    }

    /**
     * CE (#726): the quality and transcode audio switches, one at a time. The newest cancels the
     * one in flight and takes its choices over.
     */
    private val streamSwitches by lazy {
        StreamSwitches(
            scope = viewModelScope,
            resolvePlayback = resolvePlayback,
            playingBitrate = maxBitrate,
            host =
                object : StreamSwitches.Host<PlayerItem> {
                    override fun idOf(item: PlayerItem) = item.itemId

                    override fun queue(): List<PlayerItem> = items

                    // CE (#580): the playing item keeps its audio track when the switch leads to
                    // a transcode, which carries one track.
                    override fun playing() =
                        StreamSwitches.Playing(
                            itemId = currentPlayerItem()?.itemId,
                            audio = selectedAudioChoice(),
                        )

                    override fun forget(itemId: ItemId) = playlistManager.forget(itemId)

                    override suspend fun recreate(
                        item: PlayerItem,
                        bitrate: Int,
                        playingAudio: StoredChoice?,
                        pickedAudio: Int?,
                    ) =
                        playlistManager.recreatePlayerItem(
                            item,
                            selectedAudio = playingAudio,
                            audioStreamIndex = pickedAudio,
                            maxBitrate = bitrate,
                        )

                    override fun showBitrate(bitrate: Int) {
                        maxBitrate = bitrate
                    }

                    override fun swapIn(rebuilt: List<PlayerItem>) = swapInQueue(rebuilt)

                    override fun failed(error: Exception) {
                        Timber.e(error)
                        // #825: the reason in plain words, not the exception's own text.
                        texts.showMessage(switchFailureText(error))
                    }
                },
        )
    }

    private suspend fun getSegments(itemId: ItemId, epoch: Long) {
        if (epoch != segmentLoadEpoch || _uiState.value.currentItemId != itemId) return
        val segments =
            try {
                device.debugSegments() ?: media.getSegments(itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
                emptyList()
            }
        if (epoch != segmentLoadEpoch || _uiState.value.currentItemId != itemId) return
        segmentTracker.setSegments(segments)
        if (segmentsOnSeekBar) _uiState.update { it.copy(currentSegments = segments) }
    }

    private suspend fun getTrickplay(item: PlayerItem) {
        if (appVariant == AppVariant.TV) {
            getTvTrickplay(item)
            return
        }
        _uiState.value.currentTrickplay?.loader?.release()
        // CE (#594): an item without trickplay clears the previous item's, which would otherwise
        // show its thumbnails on this item's seek bar.
        val trickplayInfo = item.trickplayInfo
        if (trickplayInfo == null) {
            _uiState.update { it.copy(currentTrickplay = null) }
            return
        }
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        // Hand the consumer a loader instead of decoding the whole strip: a long film is
        // hundreds of bitmaps, which is a lot of memory and network while the player is starting.
        val loader =
            TrickplayLoader(
                media = media,
                itemId = item.itemId,
                // CE (#860): the tiles of the version that plays, whose layout trickplayInfo is.
                mediaSourceId = item.mediaSourceId,
                width = trickplayInfo.width,
                height = trickplayInfo.height,
                tileWidth = trickplayInfo.tileWidth,
                tileHeight = trickplayInfo.tileHeight,
                thumbnailCount = trickplayInfo.thumbnailCount,
                interval = trickplayInfo.interval,
            )
        _uiState.update {
            it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, loader = loader))
        }
    }

    /**
     * CE (#134): the TV box is weak and 32-bit, so TV always takes the lazy path, decoding one
     * thumbnail at a time at the size it's shown at. The sheet for the start position is fetched
     * right away, so the first seek shows a thumbnail without waiting for the network.
     */
    private fun getTvTrickplay(item: PlayerItem) {
        _uiState.value.currentTrickplay?.loader?.release()
        val trickplayInfo = item.trickplayInfo
        if (trickplayInfo == null) {
            _uiState.update { it.copy(currentTrickplay = null) }
            return
        }
        val tiles =
            TrickplayTiles(
                width = trickplayInfo.width,
                height = trickplayInfo.height,
                tileWidth = trickplayInfo.tileWidth,
                tileHeight = trickplayInfo.tileHeight,
                thumbnailCount = trickplayInfo.thumbnailCount,
                interval = trickplayInfo.interval,
            )
        val loader =
            TrickplayRegionLoader(
                media = media,
                itemId = item.itemId,
                mediaSourceId = item.mediaSourceId,
                tiles = tiles,
                targetWidth = (TV_TRICKPLAY_WIDTH_DP * device.displayDensity).toInt(),
            )
        _uiState.update {
            it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, loader = loader))
        }
        viewModelScope.launch { loader.prefetch(item.playbackPosition) }
    }

    /** The skip button was pressed for [segment]. */
    fun skipSegment(segment: Segment) {
        val state = uiState.value
        val itemId = state.currentItemId?.asString() ?: return
        if (itemId != player.currentMediaItem?.mediaId || state.currentSegment !== segment) return
        val target = segmentTracker.manualSkipTarget(
            segment, player.currentPosition, player.duration, player.hasNextMediaItem(),
        ) ?: return
        markUserInteraction()
        skipTo(target)
    }

    private fun skipTo(target: SkipTarget) {
        _uiState.update { it.copy(currentSegment = null, skipButtonInWindow = false) }
        when (target) {
            is SkipTarget.SeekTo -> player.seekTo(target.positionMs)
            SkipTarget.NextItem -> {
                // Exact position for the stop report onMediaItemTransition sends for this item.
                // Past 90 % of the runtime, that report marks the item as played (#31); so does
                // leaving from the closing outro, wherever it starts (#616).
                refreshPlayingSnapshotMovingOn()
                player.seekToNextMediaItem()
            }
            // An automatic outro skip with autoplay off: end the item and close the player.
            SkipTarget.EndItem -> {
                refreshPlayingSnapshotMovingOn()
                endItemWithoutAdvancing()
            }
        }
    }

    private fun skipButtonText(segment: Segment, target: SkipTarget): Int =
        if (target == SkipTarget.NextItem) {
            R.string.player_controls_next_episode
        } else {
            when (segment.type) {
                SegmentType.INTRO -> R.string.player_controls_skip_intro
                SegmentType.OUTRO -> R.string.player_controls_skip_outro
                SegmentType.RECAP -> R.string.player_controls_skip_recap
                SegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                SegmentType.PREVIEW -> R.string.player_controls_skip_preview
                SegmentType.UNKNOWN -> R.string.player_controls_skip_unknown
            }
        }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        val state = uiState.value
        val id = state.currentItemId?.asString() ?: return emptyList()
        return if (id == player.currentMediaItem?.mediaId) state.currentChapters else emptyList()
    }

    private fun chapterDurationMs(): Long? = player.duration.takeIf { it != C.TIME_UNSET }

    private fun getNextChapterIndex(): Int? =
        ChapterNavigation.nextIndex(getChapters(), player.currentPosition, chapterDurationMs(), PlayerChapter::startPosition)

    /** Restart the current chapter after five seconds; otherwise seek to the previous one. */
    private fun getPreviousChapterIndex(): Int? =
        ChapterNavigation.previousIndex(getChapters(), player.currentPosition, chapterDurationMs(), PlayerChapter::startPosition)

    fun isLastChapter(): Boolean =
        ChapterNavigation.isLast(getChapters(), player.currentPosition, chapterDurationMs(), PlayerChapter::startPosition)

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.takeIf { ChapterNavigation.isSeekableStart(it.startPosition, chapterDurationMs()) }?.also { chapter ->
            player.seekTo(chapter.startPosition)
        }
    }

    fun onAction(action: PlayerAction) {
        when (action) {
            is PlayerAction.JumpToChapter -> {
                if (matchesChapterSelection(action.index, action.itemId, action.startPosition)) {
                    seekToChapter(action.index)
                }
            }
        }
    }

    private fun matchesChapterSelection(index: Int, itemId: ItemId?, startPosition: Long): Boolean {
        val state = uiState.value
        return ChapterNavigation.matchesSelection(
            itemId?.asString(), state.currentItemId?.asString(), player.currentMediaItem?.mediaId,
            startPosition, state.currentChapters.getOrNull(index)?.startPosition,
        )
    }

    /**
     * Build the URL for a chapter thumbnail. Returns `null` when no item is loaded yet, when the
     * index is out of bounds, or when the server did not extract a thumbnail for this chapter.
     */
    fun chapterImageUrl(chapterIndex: Int, expectedItemId: ItemId?, startPosition: Long): String? {
        if (!matchesChapterSelection(chapterIndex, expectedItemId, startPosition)) return null
        val state = uiState.value
        val itemId = state.currentItemId ?: return null
        val chapter = state.currentChapters.getOrNull(chapterIndex) ?: return null
        val tag = chapter.imageTag ?: return null
        return media.chapterImageUrl(itemId, chapterIndex, tag)
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        markUserInteraction()
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        markUserInteraction()
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
        if (isPlaying) {
            sleepTimer.onResumed()
            sleepTimerEndedItemId?.let { continueAfterSleepTimerEnd(it) }
        }
        if (isBackgroundAudioEnabled) sessionStore.onPlayingChanged(isPlaying)
        if (isPlaying && isBackgroundAudioEnabled) startBackgroundProgressReports()
        if (isPlaying) reportPlayingIfToldPaused()
    }

    /**
     * Keeps reporting progress to the server while the session plays without a started player
     * screen, whose own loop reports otherwise: after Home as well as once the activity is gone
     * (#677). It stops by itself once playback stops.
     */
    private fun startBackgroundProgressReports() {
        if (backgroundProgressJob?.isActive == true) return
        backgroundProgressJob = viewModelScope.launch {
            while (player.isPlaying) {
                if (!sessionStore.isUiStarted) updatePlaybackProgress()
                delay(5000L)
            }
        }
    }

    private var backgroundProgressJob: Job? = null

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        endDecisionEpoch++
        engineChange.invalidate()
        super.onPositionDiscontinuity(oldPosition, newPosition, reason)
        // Player.DISCONTINUITY_REASON_SEEK fires for user-driven seeks (controls + gestures both
        // end up here). It ALSO fires for our own auto-advance: with pauseAtEndOfMediaItems the
        // app performs the transition to the next item via an explicit seekToNextMediaItem(), which
        // the player reports as a seek, not as an AUTO_TRANSITION. autoAdvanceToNextItem() arms
        // pendingAutoAdvanceSeek before that call so we can tell the two apart here — a
        // programmatic
        // advance must not count as a user interaction (that would reset the still-watching counter
        // and refresh the inactivity timer, so the prompt could never fire).
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            stillWatchingPrompt.invalidate()
            if (pendingAutoAdvanceSeek) {
                pendingAutoAdvanceSeek = false
            } else {
                markUserInteraction()
            }
        }
    }
}

/** How often a running sleep timer updates [PlayerViewModel.sleepTimerState] and checks its end. */
private const val SLEEP_TIMER_TICK_MS = 1_000L

/** CE (#619): the largest subtitle file read for the sync sheet's cues. */
private const val MAX_SUBTITLE_BYTES = 5L * 1024 * 1024

/** How often [PlayerViewModel.upNext] is updated. */
private const val UP_NEXT_TICK_MS = 500L

/** `S01E02` (VISION §4), `S01E02-E03` for a double episode, or null without numbers. */
internal fun episodeLabel(item: PlayerItem): String? {
    val season = item.parentIndexNumber ?: return null
    val episode = item.indexNumber ?: return null
    val end = item.indexNumberEnd?.let { "-E%02d".format(it) }.orEmpty()
    return "S%02dE%02d%s".format(season, episode, end)
}
