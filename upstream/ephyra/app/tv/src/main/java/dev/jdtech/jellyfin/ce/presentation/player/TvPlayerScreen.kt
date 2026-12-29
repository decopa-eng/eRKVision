package dev.jdtech.jellyfin.ce.presentation.player

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import dagger.hilt.android.EntryPointAccessors
import dev.jdtech.jellyfin.ce.ui.focus.EphyraFocusScale
import dev.jdtech.jellyfin.ce.ui.focus.ephyraButtonBorder
import dev.jdtech.jellyfin.ce.ui.focus.ephyraFocusedBorder
import dev.jdtech.jellyfin.ce.ui.focus.ephyraFocusedGlow
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.ephyra.SeekBarSegment
import dev.jdtech.jellyfin.core.presentation.ephyra.seekBarSegments
import dev.jdtech.jellyfin.core.presentation.household.documentPickerHandlerAvailable
import dev.jdtech.jellyfin.core.presentation.spoiler.LocalSpoilers
import dev.jdtech.jellyfin.di.SubtitleStyleEntryPoint
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.playback.rule.ChapterNavigation
import dev.jdtech.jellyfin.domain.playback.rule.SleepTimerOption
import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingTracker
import dev.jdtech.jellyfin.player.local.R as PlayerR
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleFailure
import dev.jdtech.jellyfin.player.local.mapping.TrackDialogSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerAction
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.local.presentation.label
import dev.jdtech.jellyfin.presentation.theme.spacings
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.ui.components.Direction
import dev.jdtech.jellyfin.ui.components.ItemPoster
import dev.jdtech.jellyfin.ui.components.ProgressBadge
import dev.jdtech.jellyfin.ui.components.player.ChapterListDialog
import dev.jdtech.jellyfin.utils.ObserveAsEvents
import dev.jdtech.jellyfin.utils.applySubtitleStyle
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

private enum class PlayerDialog {
    AUDIO,
    SUBTITLES,
    SPEED,
    SLEEP_TIMER,
    CHAPTERS,
}

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

/**
 * CE (#126, ADR 0004): the TV player screen, on the shared [PlayerViewModel]. It replaces the
 * upstream `ui/PlayerScreen` (ADR 0001): seeking with the remote, media keys, and audio, subtitle
 * and speed dialogs.
 */
@OptIn(UnstableApi::class)
@Composable
fun TvPlayerScreen(
    itemId: ItemId,
    itemKind: String,
    startFromBeginning: Boolean,
    mediaSourceId: MediaSourceId? = null,
    shuffle: Boolean = false,
    navigateBack: () -> Unit,
) {
    val viewModel = hiltViewModel<PlayerViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // #257: the position ticks every PROGRESS_TICK_MS while playing. The root keeps the State
    // without reading it, so only the time labels and the seek bar follow the ticks; the root
    // reads play state and duration through derivedStateOf, which only change now and then.
    // The flow stays collected while the controls are hidden: each tick also refreshes the
    // ViewModel's playing snapshot, which the stop report at an item change uses.
    val progress = viewModel.progress.collectAsStateWithLifecycle()
    val isPlaying by remember { derivedStateOf { progress.value.isPlaying } }
    val durationMs by remember { derivedStateOf { progress.value.durationMs } }
    val positionMs = remember { { progress.value.positionMs } }
    val queue by viewModel.queue.collectAsStateWithLifecycle()
    // CE (#272): the "Up next" card at the end of an episode.
    val upNext by viewModel.upNext.collectAsStateWithLifecycle()
    // CE (#298): ticks once a second while a timer runs; only the overlay's label reads the time.
    val sleepTimer = viewModel.sleepTimerState.collectAsStateWithLifecycle()
    val sleepTimerActive by remember {
        derivedStateOf { sleepTimer.value.option != SleepTimerOption.Off }
    }
    val sleepTimerRemainingMs = remember { { sleepTimer.value.remainingMs } }
    val player = viewModel.player
    // CE (#463): the last error that was not the start of a wait for the network, until playback
    // resumes or is tried again. The wait itself is in uiState.
    var playbackError by remember { mutableStateOf<PlayerEvents.PlayerError?>(null) }
    val problem =
        playbackProblem(
            waitingForNetwork = uiState.waitingForNetwork,
            hasError = playbackError != null,
            nothingLoaded = playbackError?.nothingLoaded == true,
        )
    var controlsVisible by remember { mutableStateOf(true) }
    var interactions by remember { mutableIntStateOf(0) }
    // CE (#462): play again after Home or standby if it was playing, or show the controls.
    val resumeOnReturn = remember { TvResumeOnReturn() }

    val context = LocalContext.current
    fun showSubtitleFailure(reason: DeviceSubtitleFailure) {
        val message = when (reason) {
            DeviceSubtitleFailure.UNREADABLE -> PlayerR.string.ce_subtitle_file_unreadable
            DeviceSubtitleFailure.NOT_SUBTITLE -> PlayerR.string.ce_subtitle_file_not_subtitle
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    ObserveAsEvents(viewModel.eventsChannelFlow) { event ->
        when (event) {
            // Sent when the queue ends, or when an episode ends with autoplay off.
            is PlayerEvents.NavigateBack -> navigateBack()
            // CE (#131): shown as a message with a way out, instead of a black screen.
            is PlayerEvents.PlayerError -> if (!event.waitingForNetwork) playbackError = event
            is PlayerEvents.IsPlayingChanged -> Unit
            // CE (#298): paused by the sleep timer; the controls come up with focus on Play.
            is PlayerEvents.SleepTimerFired -> {
                controlsVisible = true
                interactions++
                // #462: fired while the app was away: the return must not undo its pause.
                resumeOnReturn.cancel()
            }
            is PlayerEvents.DeviceSubtitleFailed -> showSubtitleFailure(event.reason)
        }
    }

    val appPreferences = remember {
        EntryPointAccessors.fromApplication(
                context.applicationContext,
                SubtitleStyleEntryPoint::class.java,
            )
            .appPreferences()
    }
    val seekSettings = remember {
        TvSeekSettings(
            backMs =
                appPreferences.getValue(appPreferences.playerTvSeekBackInc).toLongOrNull()
                    ?: 10_000L,
            forwardMs =
                appPreferences.getValue(appPreferences.playerTvSeekForwardInc).toLongOrNull()
                    ?: 30_000L,
            okPauses = appPreferences.getValue(appPreferences.playerTvOkPauses),
        )
    }
    // CE (#1216): the remote buttons the user assigned to player actions.
    val remoteButtons = remember { readRemoteButtons(appPreferences) }

    // Keep the screen on while the player is shown.
    val currentView = LocalView.current
    DisposableEffect(Unit) {
        currentView.keepScreenOn = true
        onDispose { currentView.keepScreenOn = false }
    }

    val window = remember(context) { context.findActivity()?.window }
    val displayLifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(window, displayLifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (window != null) {
                when (event) {
                    Lifecycle.Event.ON_START -> viewModel.attachWindow(window)
                    Lifecycle.Event.ON_STOP -> viewModel.detachWindow(window)
                    else -> Unit
                }
            }
        }
        displayLifecycle.addObserver(observer)
        onDispose {
            displayLifecycle.removeObserver(observer)
            if (window != null) viewModel.detachWindow(window)
        }
    }

    // The media session is owned by PlayerViewModel; building a second one here would crash,
    // as Media3 requires session IDs to be unique.
    var lifecycle by remember { mutableStateOf(Lifecycle.Event.ON_CREATE) }
    val currentShowStillWatching by rememberUpdatedState(uiState.showStillWatching)
    val currentPlaybackError by rememberUpdatedState(playbackError)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            // #462: the PlayerView's update below pauses on ON_PAUSE; this decides what the
            // return does. Before the update runs, so playWhenReady is still the user's.
            when (event) {
                Lifecycle.Event.ON_PAUSE -> resumeOnReturn.onPause(player.playWhenReady)
                Lifecycle.Event.ON_RESUME -> {
                    val blocked = currentShowStillWatching || currentPlaybackError != null
                    when (resumeOnReturn.onResume(blocked)) {
                        TvResumeOnReturn.Action.PLAY -> player.play()
                        TvResumeOnReturn.Action.SHOW_CONTROLS ->
                            if (!player.isPlaying) {
                                controlsVisible = true
                                interactions++
                            }
                        TvResumeOnReturn.Action.NONE -> Unit
                    }
                }
                else -> Unit
            }
            lifecycle = event
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val playerListener =
            object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    resumeOnReturn.onPlayWhenReadyChanged(playWhenReady)
                }
            }
        player.addListener(playerListener)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.removeListener(playerListener)
        }
    }

    // #458: progress reports to the server, as the phone player sends them: every
    // TvProgressReports.INTERVAL_MS while the screen is shown and started, and on ON_PAUSE (in the
    // PlayerView's update below). A pause or a resume is reported at once by PlayerViewModel
    // itself (#674). Nothing posts after Home or after the screen is left.
    val progressReports = remember {
        TvProgressReports(
            send = viewModel::updatePlaybackProgress,
            isPlaying = { player.isPlaying },
        )
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                progressReports.report()
                delay(TvProgressReports.INTERVAL_MS)
            }
        }
    }

    // Drives the skip button and auto-skip for media segments, as PlayerActivity does on phone.
    LaunchedEffect(Unit) {
        if (!viewModel.shouldPollSegments()) return@LaunchedEffect
        while (true) {
            viewModel.updateCurrentSegment()
            delay(1000L)
        }
    }

    var seekIndicator by remember { mutableStateOf<SeekIndicator?>(null) }
    // CE (#1216): the track a cycle button switched to, shown for a moment.
    var trackLabel by remember { mutableStateOf<TrackLabel?>(null) }
    // CE (#1216): the audio track the cycle button is on, switched to once the presses stop.
    var pendingAudio by remember { mutableStateOf<Int?>(null) }
    // CE (#1216): the audio track last asked for. During a transcode the player reports it only
    // once the server's new stream is in, so the next press counts on from this one until then.
    var requestedAudio by remember { mutableStateOf<Int?>(null) }
    // CE (#1216): the subtitle that was on before the toggle turned subtitles off.
    var lastSubtitle by remember { mutableStateOf<String?>(null) }
    // CE (#486): the player's state, for the buffering indicator and the play/pause button.
    var playerState by remember { mutableIntStateOf(player.playbackState) }
    var playerPlayWhenReady by remember { mutableStateOf(player.playWhenReady) }
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }
    var dialog by remember { mutableStateOf<PlayerDialog?>(null) }
    var queueOpen by remember { mutableStateOf(false) }
    // Fail closed after screen recreation; a stale result must not attach to another item.
    val subtitlePicker = remember(viewModel) { TvSubtitlePickerAdmission() }
    DisposableEffect(player, subtitlePicker) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                subtitlePicker.invalidate()
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    val subtitleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data?.takeIf {
            result.resultCode == Activity.RESULT_OK && it.scheme == "content" && !it.authority.isNullOrBlank()
        }
        val current = viewModel.player.currentMediaItem?.mediaId
        subtitlePicker.finish(current, uri?.toString())?.let { viewModel.loadDeviceSubtitle(it.uri, it.preferTurkishLegacy) }
    }


    val rootFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val queueFocus = remember { FocusRequester() }
    val dialogOpenerFocus = remember { PlayerDialog.entries.associateWith { FocusRequester() } }
    val upNextFocus = remember { FocusRequester() }

    // CE (#271): the skip button shows on its own, with focus, in its first seconds in a segment,
    // and above the overlay whenever the overlay is shown, as on phone.
    val segment = uiState.currentSegment
    // The "Up next" card (#272) takes its place: it has its own Play now.
    val upNextShown = upNext != null
    val skipButtonShown =
        segment != null && uiState.skipButtonInWindow && !controlsVisible && !upNextShown
    val currentSkipButtonShown by rememberUpdatedState(skipButtonShown)
    val currentUpNextShown by rememberUpdatedState(upNextShown)

    // Hide the controls after a few seconds without a key, unless paused or a dialog is open.
    LaunchedEffect(controlsVisible, interactions, isPlaying, dialog, pendingSeekMs) {
        if (controlsVisible && isPlaying && dialog == null && pendingSeekMs == null) {
            delay(CONTROLS_HIDE_MS)
            controlsVisible = false
        }
    }
    LaunchedEffect(seekIndicator) {
        if (seekIndicator != null) {
            delay(SEEK_INDICATOR_MS)
            seekIndicator = null
        }
    }
    LaunchedEffect(trackLabel) {
        if (trackLabel != null) {
            delay(TRACK_LABEL_MS)
            trackLabel = null
        }
    }
    // CE (#1216): during a transcode each audio switch asks the server for a new stream, so a run
    // of presses switches once, to the track the last press showed.
    fun switchAudio(index: Int) {
        pendingAudio = null
        if (index != viewModel.trackChoices(C.TRACK_TYPE_AUDIO).selected) {
            requestedAudio = index
            viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index)
        }
    }
    LaunchedEffect(pendingAudio) {
        val index = pendingAudio ?: return@LaunchedEffect
        delay(AUDIO_CYCLE_SETTLE_MS)
        switchAudio(index)
    }
    // A track position of one item means nothing for the next.
    LaunchedEffect(uiState.currentItemId) {
        pendingAudio = null
        requestedAudio = null
    }
    // Focus follows the controls: the play button when they show, the screen (or the skip
    // button) when they hide, so the key handler always gets the keys.
    LaunchedEffect(controlsVisible, skipButtonShown, upNextShown) {
        if (controlsVisible) {
            focusWhenReady(playPauseFocus)
        } else {
            queueOpen = false
            // CE (#272): the "Up next" card takes focus without opening the overlay.
            if (upNextShown) focusWhenReady(upNextFocus)
            else if (!skipButtonShown) focusWhenReady(rootFocus)
        }
    }
    // The queue opens with Down from the buttons, with focus on the next episode.
    LaunchedEffect(queueOpen) { if (queueOpen) focusWhenReady(queueFocus) }
    // Nothing left to queue (the last episode started): close it so focus isn't lost.
    LaunchedEffect(queue.isEmpty()) {
        if (queue.isEmpty() && queueOpen) {
            queueOpen = false
            focusWhenReady(playPauseFocus)
        }
    }

    val controls = remember {
        object : TvPlayerControls {
            override val controlsVisible: Boolean
                get() = controlsVisible

            override val skipButtonShown: Boolean
                get() = currentSkipButtonShown

            override val upNextShown: Boolean
                get() = currentUpNextShown

            override val positionMs: Long
                get() = player.currentPosition.coerceAtLeast(0L)

            override val durationMs: Long
                get() = player.duration.takeIf { it != C.TIME_UNSET } ?: progress.value.durationMs

            override fun showControls() {
                controlsVisible = true
                interactions++
            }

            // Back: an open queue closes first, then the controls.
            override fun hideControls() {
                if (queueOpen) {
                    queueOpen = false
                    playPauseFocus.requestFocus()
                    interactions++
                } else {
                    controlsVisible = false
                }
            }

            override fun onUserInteraction() {
                interactions++
            }

            override fun showSeekIndicator(targetMs: Long, forward: Boolean) {
                seekIndicator = SeekIndicator(targetMs, forward)
            }

            override fun seekTo(positionMs: Long) {
                player.seekTo(positionMs)
            }

            // #486: on what the player means to do, so a press during buffering pauses.
            // #463: Play on a player that stopped on an error loads again.
            override fun togglePlayPause() {
                if (showsPlayButton(player.playWhenReady, player.playbackState)) {
                    retryPlayback(player)
                } else {
                    player.pause()
                }
                showControls()
            }

            override fun play() = player.play()

            override fun pause() = player.pause()

            override fun next() {
                if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            }

            override fun previous() = player.seekToPrevious()

            override fun stop() = navigateBack()

            override fun openAudioDialog() {
                // CE (#1216): a cycle still waiting switches now, so the menu doesn't undo a pick.
                pendingAudio?.let { switchAudio(it) }
                requestedAudio = null
                dialog = PlayerDialog.AUDIO
            }

            override fun openSubtitleDialog() {
                dialog = PlayerDialog.SUBTITLES
            }

            override fun cycleAudio() {
                val choices = viewModel.trackChoices(C.TRACK_TYPE_AUDIO)
                if (requestedAudio == choices.selected) requestedAudio = null
                val next =
                    TrackCycle.nextAudio(
                        choices.names.size,
                        pendingAudio ?: requestedAudio ?: choices.selected,
                    )
                if (next != null) pendingAudio = next
                val name = next?.let { choices.names[it] } ?: context.getString(PlayerR.string.none)
                trackLabel = TrackLabel(context.getString(PlayerR.string.ce_tv_track_audio, name))
            }

            override fun cycleSubtitles() {
                val choices = viewModel.trackChoices(C.TRACK_TYPE_TEXT)
                val next = TrackCycle.nextSubtitle(choices.names.size, choices.selected)
                showSubtitle(choices.names, next)
            }

            override fun toggleSubtitles() {
                val choices = viewModel.trackChoices(C.TRACK_TYPE_TEXT)
                if (choices.selected >= 0) lastSubtitle = choices.names[choices.selected]
                val next = TrackCycle.toggleSubtitles(choices.names, choices.selected, lastSubtitle)
                showSubtitle(choices.names, next)
            }

            private fun showSubtitle(names: List<String>, index: Int) {
                if (names.isNotEmpty()) viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index)
                val name = names.getOrNull(index) ?: context.getString(PlayerR.string.none)
                trackLabel =
                    TrackLabel(context.getString(PlayerR.string.ce_tv_track_subtitles, name))
            }

            override fun cancelUpNext() = viewModel.cancelUpNext()
        }
    }
    val keyHandler = remember {
        TvPlayerKeyHandler(controls, { seekSettings }, buttons = { remoteButtons })
    }
    // #459: an OK-up after a dialog or the queue opened or closed is not the handler's.
    LaunchedEffect(dialog, queueOpen) { keyHandler.forgetOkPress() }
    // #257: built once, so PlayerControls gets the same callbacks on every recomposition.
    val callbacks = remember {
        PlayerControlsCallbacks(
            onOpenQueue = { queueOpen = true },
            onQueueClosed = { queueOpen = false },
            onPlayQueueItem = { id ->
                viewModel.playQueueItem(id)
                controlsVisible = false
            },
            onPrevious = controls::previous,
            onNext = controls::next,
            onPendingSeekChange = { pendingSeekMs = it },
            onSeek = { player.seekTo(it) },
            onPlayPause = controls::togglePlayPause,
            onOpenDialog = { dialog = it },
            onInteraction = { interactions++ },
        )
    }

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(Color.Black)
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    // Any key means someone is watching, as a touch does on phone: it resets the
                    // still-watching counters.
                    if (event.type == KeyEventType.KeyDown) viewModel.markUserInteraction()
                    keyHandler.onKeyEvent(
                        event.key.nativeKeyCode,
                        native.action,
                        native.repeatCount,
                    )
                }
                .focusRequester(rootFocus)
                .focusable(),
    ) {
        AndroidView(
            factory = { context ->
                PlayerView(context).also { playerView ->
                    viewModel.bindPlaybackSurface(playerView) { playerView.player = it }
                    playerView.useController = false
                    viewModel.initializePlayer(
                        itemId = itemId,
                        itemKind = itemKind,
                        startFromBeginning = startFromBeginning,
                        mediaSourceId = mediaSourceId,
                        shuffle = shuffle,
                    )
                    playerView.setBackgroundColor(
                        context.resources.getColor(android.R.color.black, context.theme),
                    )
                    // PlayerView creates its own SubtitleView when useController = false.
                    playerView.subtitleView?.applySubtitleStyle(appPreferences)
                }
            },
            onRelease = { viewModel.unbindPlaybackSurface(it) },
            update = {
                when (lifecycle) {
                    Lifecycle.Event.ON_PAUSE -> {
                        it.onPause()
                        it.player?.pause()
                        progressReports.report()
                    }
                    Lifecycle.Event.ON_RESUME -> it.onResume()
                    else -> Unit
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        TvBufferingIndicator(
            shown =
                bufferingShown(
                    playbackState = playerState,
                    fileLoaded = uiState.fileLoaded,
                    hasError = problem != null,
                    pendingSeek = pendingSeekMs != null,
                    stillWatching = uiState.showStillWatching,
                ),
            modifier = Modifier.align(Alignment.Center),
        )

        // CE (#134): with the controls hidden, the thumbnail sits above the seek indicator.
        val indicatorFrame =
            rememberTrickplayFrame(
                uiState.currentTrickplay,
                seekIndicator?.targetMs?.takeIf { !controlsVisible },
            )
        seekIndicator?.let { indicator ->
            if (!controlsVisible) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier =
                        Modifier.align(Alignment.TopCenter)
                            .padding(top = MaterialTheme.spacings.large),
                ) {
                    indicatorFrame?.let {
                        TrickplayThumbnail(
                            frame = it,
                            timeText = null,
                            modifier = Modifier.padding(bottom = MaterialTheme.spacings.small),
                        )
                    }
                    SeekIndicatorView(
                        indicator = indicator,
                        durationMs = durationMs,
                        modifier = Modifier,
                    )
                }
            }
        }

        // CE (#1216): the track a cycle button chose; the seek indicator goes first.
        trackLabel
            ?.takeIf { seekIndicator == null || controlsVisible }
            ?.let { label ->
                TrackLabelView(
                    label = label,
                    modifier =
                        Modifier.align(Alignment.TopCenter)
                            .padding(top = MaterialTheme.spacings.large),
                )
            }

        if (skipButtonShown && segment != null) {
            val skipFocus = remember { FocusRequester() }
            Box(
                modifier = Modifier.fillMaxSize().padding(MaterialTheme.spacings.large).zIndex(1f),
                contentAlignment = Alignment.BottomEnd,
            ) {
                SkipButton(
                    stringRes = uiState.currentSkipButtonStringRes,
                    onClick = { viewModel.skipSegment(segment) },
                    modifier = Modifier.focusRequester(skipFocus),
                )
            }
            LaunchedEffect(segment) { focusWhenReady(skipFocus) }
        }

        // CE (#272): with the overlay hidden, the "Up next" card sits bottom right with focus.
        upNext?.let { state ->
            if (!controlsVisible) {
                Box(
                    modifier =
                        Modifier.fillMaxSize().padding(MaterialTheme.spacings.large).zIndex(1f),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    TvUpNextCard(
                        state = state,
                        queue = queue,
                        playNowFocus = upNextFocus,
                        onPlayNow = viewModel::playUpNextNow,
                        onCancel = viewModel::cancelUpNext,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Clock()
        }

        // CE (#464): while the seek bar's thumbnail shows, what it can cover gives way.
        val seekPreview = rememberTrickplayFrame(uiState.currentTrickplay, pendingSeekMs)
        val giveWayAlpha =
            rememberGiveWayAlpha(seekPreviewShown(pendingSeekMs != null, seekPreview != null))

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(horizontalAlignment = Alignment.End) {
                // CE (#272): with the overlay shown the "Up next" card sits above it, reachable
                // with Up; focus stays on Play/Pause.
                upNext?.let { state ->
                    TvUpNextCard(
                        state = state,
                        queue = queue,
                        playNowFocus = upNextFocus,
                        onPlayNow = viewModel::playUpNextNow,
                        onCancel = {
                            viewModel.cancelUpNext()
                            playPauseFocus.requestFocus()
                        },
                        modifier =
                            Modifier.givesWayToSeekPreview(giveWayAlpha)
                                .padding(
                                    end = MaterialTheme.spacings.default * 2,
                                    bottom = MaterialTheme.spacings.medium,
                                )
                                .onFocusChanged { if (it.hasFocus) interactions++ },
                    )
                }
                // With the overlay shown the button sits above it, reachable with Up from the seek
                // bar; focus stays on Play/Pause.
                if (segment != null && !upNextShown) {
                    SkipButton(
                        stringRes = uiState.currentSkipButtonStringRes,
                        onClick = {
                            viewModel.skipSegment(segment)
                            playPauseFocus.requestFocus()
                        },
                        modifier =
                            Modifier.givesWayToSeekPreview(giveWayAlpha)
                                .padding(
                                    end = MaterialTheme.spacings.default * 2,
                                    bottom = MaterialTheme.spacings.medium,
                                )
                                .onFocusChanged { if (it.isFocused) interactions++ },
                    )
                }
                val item = uiState.currentItem
                PlayerControls(
                    seriesName = item?.seriesName,
                    title =
                        item?.let {
                            episodeLine(
                                it.parentIndexNumber,
                                it.indexNumber,
                                it.indexNumberEnd,
                                it.name,
                            )
                        } ?: uiState.currentItemTitle,
                    playbackSpeed = viewModel.playbackSpeed,
                    queue = queue,
                    queueOpen = queueOpen,
                    queueFocus = queueFocus,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    showPause = !showsPlayButton(playerPlayWhenReady, playerState),
                    pendingSeekMs = pendingSeekMs,
                    seekPreview = seekPreview,
                    giveWayAlpha = giveWayAlpha,
                    seekSettings = seekSettings,
                    chapterMarkers =
                        remember(uiState.currentChapters, uiState.chapterTimeline, uiState.currentItemId) {
                            uiState.chapterTimeline.markerFractions(uiState.currentItemId?.asString(), uiState.currentChapters) { it.startPosition }
                        },
                    segmentMarkers =
                        remember(uiState.currentSegments, durationMs) {
                            seekBarSegments(uiState.currentSegments, durationMs)
                        },
                    hasChapters = remember(uiState.currentChapters, uiState.chapterTimeline, uiState.currentItemId) {
                        uiState.chapterTimeline.visibleIndices(uiState.currentItemId?.asString(), uiState.currentChapters) { it.startPosition }.isNotEmpty()
                    },
                    sleepTimerActive = sleepTimerActive,
                    sleepTimerRemainingMs = sleepTimerRemainingMs,
                    playPauseFocus = playPauseFocus,
                    dialogOpenerFocus = dialogOpenerFocus,
                    callbacks = callbacks,
                )
            }
        }
    }

    // CE (#450): after a lost connection the player loads again by itself; the error goes with
    // it once playback is back.
    DisposableEffect(player) {
        val recoveryListener =
            object : androidx.media3.common.Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    playerState = playbackState
                    if (playbackState == androidx.media3.common.Player.STATE_READY) {
                        playbackError = null
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    playerPlayWhenReady = playWhenReady
                }
            }
        player.addListener(recoveryListener)
        playerState = player.playbackState
        playerPlayWhenReady = player.playWhenReady
        onDispose { player.removeListener(recoveryListener) }
    }

    problem?.let {
        TvPlaybackProblemDialog(
            problem = it,
            retrying = playerState == androidx.media3.common.Player.STATE_BUFFERING,
            onRetry = {
                playbackError = null
                if (it == PlaybackProblem.START_FAILED) {
                    viewModel.initializePlayer(
                        itemId = itemId,
                        itemKind = itemKind,
                        startFromBeginning = startFromBeginning,
                        mediaSourceId = mediaSourceId,
                        shuffle = shuffle,
                    )
                } else {
                    retryPlayback(player)
                }
            },
            onExit = navigateBack,
        )
    }

    // #238: at the end of an item the ViewModel pauses on its last frame and waits for this
    // prompt (by default after three episodes in a row) instead of advancing. Without it the TV
    // player sat paused with nothing on screen.
    if (uiState.showStillWatching) {
        val promptId = uiState.stillWatchingPromptId
        key(promptId) {
            StillWatchingDialog(
                endsAtMs = uiState.stillWatchingEndsAtMs,
                onContinue = { viewModel.acknowledgeStillWatching(promptId) },
                onStop = { viewModel.dismissStillWatching(promptId) },
            )
        }
    }
    // Stopped, or timed out: the player stays paused on the finished item, so show the controls.
    var stillWatchingShown by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.showStillWatching) {
        if (uiState.showStillWatching) {
            stillWatchingShown = true
        } else if (stillWatchingShown) {
            stillWatchingShown = false
            if (player.playWhenReady) return@LaunchedEffect
            controlsVisible = true
            interactions++
            focusWhenReady(playPauseFocus)
        }
    }

    dialog?.let { open ->
        val close: () -> Unit = {
            dialog = null
            interactions++
        }
        when (open) {
            PlayerDialog.AUDIO -> {
                val version by viewModel.tracksVersion.collectAsStateWithLifecycle()
                val snapshot = remember(uiState.currentItemId, version) {
                    TrackDialogSnapshot(viewModel.player.currentMediaItem?.mediaId, viewModel.tracksVersion.value)
                }
                val choices = remember(snapshot) { viewModel.trackChoices(C.TRACK_TYPE_AUDIO) }
                TvSelectionDialog(
                    title = stringResource(PlayerR.string.select_audio_track),
                    options = choices.names,
                    selectedIndex = choices.selected.coerceAtLeast(0),
                    onSelect = { index ->
                        if (snapshot.canSelect(viewModel.player.currentMediaItem?.mediaId, viewModel.tracksVersion.value, index, choices.names.size)) {
                            viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index)
                        }
                    },
                    onDismiss = close,
                )
            }
            PlayerDialog.SUBTITLES -> {
                val version by viewModel.tracksVersion.collectAsStateWithLifecycle()
                val snapshot = remember(uiState.currentItemId, version) {
                    TrackDialogSnapshot(viewModel.player.currentMediaItem?.mediaId, viewModel.tracksVersion.value)
                }
                val choices = remember(snapshot) { viewModel.trackChoices(C.TRACK_TYPE_TEXT) }
                // Observed: the next item starts at 0 also while the dialog is open.
                val delayMs by viewModel.subtitleDelay.collectAsStateWithLifecycle()
                TvSubtitleDialog(
                    options = listOf(stringResource(PlayerR.string.none)) + choices.names,
                    selectedIndex = choices.selected + 1,
                    subtitleDelayMs = delayMs,
                    onSelectTrack = { index ->
                        // The list includes the None row at zero; map only a current displayed row.
                        if (snapshot.canSelect(viewModel.player.currentMediaItem?.mediaId, viewModel.tracksVersion.value, index, choices.names.size + 1)) {
                            viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index - 1)
                        }
                    },
                    onDelayChanged = { newDelay -> viewModel.setSubtitleDelay(newDelay) },
                    onLoadFromDevice = { legacy ->
                        if (subtitlePicker.begin(viewModel.player.currentMediaItem?.mediaId, legacy)) {
                            try {
                                val document = ActivityResultContracts.OpenDocument().createIntent(context, arrayOf("*/*"))
                                val content = ActivityResultContracts.GetContent().createIntent(context, "*/*")
                                fun route(intent: android.content.Intent): android.content.Intent? {
                                    val pm = context.packageManager
                                    fun candidate(info: android.content.pm.ActivityInfo?): TvSubtitleHandler? {
                                        if (info == null || !info.exported || !info.enabled ||
                                            !documentPickerHandlerAvailable(info.packageName, info.name)) return null
                                        if (!info.permission.isNullOrBlank() &&
                                            context.checkSelfPermission(info.permission) != PackageManager.PERMISSION_GRANTED) return null
                                        return TvSubtitleHandler(info.packageName, info.name)
                                    }
                                    val preferred = candidate(pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo)
                                    val candidates = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                                        .mapNotNull { candidate(it.activityInfo) }
                                    val handler = chooseTvSubtitleHandler(preferred, candidates) ?: return null
                                    return intent.setClassName(handler.packageName, handler.className)
                                }
                                val intent = route(document) ?: route(content)
                                if (intent == null) {
                                    subtitlePicker.finish(null, null)
                                    showSubtitleFailure(DeviceSubtitleFailure.UNREADABLE)
                                } else {
                                    // Keep the dialog if launch itself fails.
                                    subtitleLauncher.launch(intent)
                                    close()
                                }
                            } catch (_: ActivityNotFoundException) {
                                subtitlePicker.finish(null, null)
                                showSubtitleFailure(DeviceSubtitleFailure.UNREADABLE)
                            } catch (_: SecurityException) {
                                subtitlePicker.finish(null, null)
                                showSubtitleFailure(DeviceSubtitleFailure.UNREADABLE)
                            }
                        }
                    },
                    onDismiss = close,
                )
            }
            PlayerDialog.SPEED ->
                TvSelectionDialog(
                    title = stringResource(PlayerR.string.select_playback_speed),
                    options = SPEEDS.map { "${it}x".replace(".0x", "x") },
                    selectedIndex = SPEEDS.indexOf(viewModel.playbackSpeed).coerceAtLeast(0),
                    onSelect = { viewModel.selectSpeed(SPEEDS[it]) },
                    onDismiss = close,
                )
            PlayerDialog.SLEEP_TIMER -> {
                val choices = viewModel.sleepTimerChoices
                TvSelectionDialog(
                    title = stringResource(PlayerR.string.sleep_timer),
                    options = choices.map { it.label(context) },
                    selectedIndex = choices.indexOf(sleepTimer.value.option).coerceAtLeast(0),
                    onSelect = { viewModel.setSleepTimer(choices[it]) },
                    onDismiss = close,
                )
            }
            PlayerDialog.CHAPTERS -> {
                // Keep the displayed item and markers together until the dialog closes.
                // Reading the delegated live state inside a row callback can select another item.
                val chapterState = remember { uiState }
                ChapterListDialog(
                    chapters = chapterState.currentChapters,
                    timeline = uiState.chapterTimeline.takeIf { uiState.currentItemId == chapterState.currentItemId && uiState.currentChapters == chapterState.currentChapters } ?: ChapterNavigation.Timeline(),
                    expectedItemId = chapterState.currentItemId?.asString(),
                    chapterImageUrl = { index ->
                        chapterState.currentChapters.getOrNull(index)?.let { chapter ->
                            viewModel.chapterImageUrl(index, chapterState.currentItemId, chapter.startPosition)
                        }
                    },
                    onChapterSelected = { index ->
                        chapterState.currentChapters.getOrNull(index)?.let { chapter ->
                            viewModel.onAction(
                                PlayerAction.JumpToChapter(index, chapterState.currentItemId, chapter.startPosition),
                            )
                        }
                    },
                    onDismiss = close,
                )
            }
        }
        // A dialog returns focus to the button that opened it. Opened with a media key while the
        // controls were hidden, there is no such button, and focus goes back to the screen.
        DisposableEffect(open) {
            onDispose {
                val target = if (controlsVisible) dialogOpenerFocus.getValue(open) else rootFocus
                target.requestFocus()
            }
        }
    }
}

@Composable
private fun PlayerControls(
    seriesName: String?,
    title: String,
    playbackSpeed: Float,
    queue: List<Item>,
    queueOpen: Boolean,
    queueFocus: FocusRequester,
    positionMs: () -> Long,
    durationMs: Long,
    showPause: Boolean,
    pendingSeekMs: Long?,
    seekPreview: ImageBitmap?,
    giveWayAlpha: () -> Float,
    seekSettings: TvSeekSettings,
    chapterMarkers: List<Float>,
    segmentMarkers: List<SeekBarSegment>,
    hasChapters: Boolean,
    sleepTimerActive: Boolean,
    sleepTimerRemainingMs: () -> Long?,
    playPauseFocus: FocusRequester,
    dialogOpenerFocus: Map<PlayerDialog, FocusRequester>,
    callbacks: PlayerControlsCallbacks,
) {
    val onInteraction = callbacks.onInteraction
    val onOpenDialog = callbacks.onOpenDialog
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .background(ControlsScrim)
                .padding(
                    horizontal = MaterialTheme.spacings.default * 2,
                    vertical = MaterialTheme.spacings.large,
                ),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small)) {
            if (!seriesName.isNullOrBlank()) {
                Text(
                    text = seriesName,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.givesWayToSeekPreview(giveWayAlpha),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.givesWayToSeekPreview(giveWayAlpha),
            )
            // A pending seek shows where it lands: the remaining time and end time follow it.
            val shownPositionMs =
                remember(pendingSeekMs, positionMs) { { pendingSeekMs ?: positionMs() } }
            val remainingMs =
                remember(shownPositionMs, durationMs) {
                    { (durationMs - shownPositionMs()).coerceAtLeast(0L) }
                }
            // CE (#134): the thumbnail sits above the time row, over where the pending position
            // lands.
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small)) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        TimeText(
                            timeMs = shownPositionMs,
                            prefix = "",
                            color =
                                if (pendingSeekMs != null) MaterialTheme.colorScheme.primary
                                else Color.White,
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        if (sleepTimerActive) SleepTimerText(remainingMs = sleepTimerRemainingMs)
                        if (durationMs > 0) {
                            EndsAtText(remainingMs = remainingMs, playbackSpeed = playbackSpeed)
                            Spacer(modifier = Modifier.width(MaterialTheme.spacings.medium))
                        }
                        TimeText(timeMs = remainingMs, prefix = "-", color = Color.White)
                    }
                    TvSeekBar(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        backStepMs = seekSettings.backMs,
                        forwardStepMs = seekSettings.forwardMs,
                        pendingMs = pendingSeekMs,
                        onPendingChange = callbacks.onPendingSeekChange,
                        onSeek = callbacks.onSeek,
                        onInteraction = onInteraction,
                        chapterMarkers = chapterMarkers,
                        segmentMarkers = segmentMarkers,
                    )
                }
                if (seekPreview != null && pendingSeekMs != null) {
                    TrickplayThumbnail(
                        frame = seekPreview,
                        timeText = formatTime(pendingSeekMs),
                        modifier =
                            Modifier.aboveAt(
                                fraction =
                                    if (durationMs > 0) pendingSeekMs.toFloat() / durationMs
                                    else 0f,
                                gap = MaterialTheme.spacings.medium,
                            ),
                    )
                }
            }
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.extraSmall))
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                modifier =
                    Modifier.focusRestorer(playPauseFocus).focusGroup().onPreviewKeyEvent { event ->
                        // Down from the buttons opens the queue below them.
                        val down =
                            event.key == Key.DirectionDown && event.type == KeyEventType.KeyDown
                        if (down && queue.isNotEmpty() && !queueOpen) {
                            callbacks.onOpenQueue()
                            true
                        } else {
                            false
                        }
                    },
            ) {
                ControlButton(
                    icon = CoreR.drawable.ic_skip_back,
                    contentDescription = stringResource(PlayerR.string.player_controls_previous),
                    focusRequester = remember { FocusRequester() },
                    onClick = callbacks.onPrevious,
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon = if (showPause) CoreR.drawable.ic_pause else CoreR.drawable.ic_play,
                    contentDescription = null,
                    focusRequester = playPauseFocus,
                    onClick = callbacks.onPlayPause,
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon = CoreR.drawable.ic_skip_forward,
                    contentDescription =
                        stringResource(PlayerR.string.player_controls_next_episode),
                    focusRequester = remember { FocusRequester() },
                    // Stays enabled on the last episode (and does nothing there): turning it off
                    // while it has focus, as the last episode starts, would lose focus.
                    onClick = callbacks.onNext,
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon = CoreR.drawable.ic_speaker,
                    contentDescription = stringResource(PlayerR.string.select_audio_track),
                    focusRequester = dialogOpenerFocus.getValue(PlayerDialog.AUDIO),
                    onClick = { onOpenDialog(PlayerDialog.AUDIO) },
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon = CoreR.drawable.ic_closed_caption,
                    contentDescription = stringResource(PlayerR.string.select_subtitle_track),
                    focusRequester = dialogOpenerFocus.getValue(PlayerDialog.SUBTITLES),
                    onClick = { onOpenDialog(PlayerDialog.SUBTITLES) },
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon = CoreR.drawable.ic_gauge,
                    contentDescription = stringResource(PlayerR.string.select_playback_speed),
                    focusRequester = dialogOpenerFocus.getValue(PlayerDialog.SPEED),
                    onClick = { onOpenDialog(PlayerDialog.SPEED) },
                    onFocus = onInteraction,
                )
                ControlButton(
                    icon =
                        if (sleepTimerActive) CoreR.drawable.ic_moon_star
                        else CoreR.drawable.ic_moon,
                    contentDescription = stringResource(PlayerR.string.sleep_timer),
                    focusRequester = dialogOpenerFocus.getValue(PlayerDialog.SLEEP_TIMER),
                    onClick = { onOpenDialog(PlayerDialog.SLEEP_TIMER) },
                    onFocus = onInteraction,
                )
                if (hasChapters) {
                    ControlButton(
                        icon = CoreR.drawable.ic_list,
                        contentDescription = stringResource(PlayerR.string.select_chapter),
                        focusRequester = dialogOpenerFocus.getValue(PlayerDialog.CHAPTERS),
                        onClick = { onOpenDialog(PlayerDialog.CHAPTERS) },
                        onFocus = onInteraction,
                    )
                }
            }
            if (queue.isNotEmpty()) {
                QueueRow(
                    queue = queue,
                    open = queueOpen,
                    focusRequester = queueFocus,
                    onClosed = callbacks.onQueueClosed,
                    onPlay = callbacks.onPlayQueueItem,
                    onFocus = onInteraction,
                )
            }
        }
    }
}

/** #257: the controls' callbacks, built once by [TvPlayerScreen] so they stay the same objects. */
private class PlayerControlsCallbacks(
    val onOpenQueue: () -> Unit,
    val onQueueClosed: () -> Unit,
    val onPlayQueueItem: (ItemId) -> Unit,
    val onPrevious: () -> Unit,
    val onNext: () -> Unit,
    val onPendingSeekChange: (Long?) -> Unit,
    val onSeek: (Long) -> Unit,
    val onPlayPause: () -> Unit,
    val onOpenDialog: (PlayerDialog) -> Unit,
    val onInteraction: () -> Unit,
)

private val ControlsScrim =
    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))

/**
 * A time label that follows the playback position. It reads [timeMs] itself and only recomposes
 * when the shown text changes, once a second, rather than on every progress tick (#257).
 */
@Composable
private fun TimeText(timeMs: () -> Long, prefix: String, color: Color) {
    val text by remember(timeMs, prefix) { derivedStateOf { prefix + formatTime(timeMs()) } }
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
}

/**
 * CE (#298): "Pauses in 12:34" while the sleep timer runs. It reads [remainingMs] itself, so only
 * this label recomposes on the timer's ticks.
 */
@Composable
private fun SleepTimerText(remainingMs: () -> Long?) {
    val remaining = remainingMs() ?: return
    Text(
        // Rounded up, so it reads 0:00 only as it pauses.
        text = stringResource(PlayerR.string.sleep_timer_pauses_in, formatTime(remaining + 999)),
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.copy(alpha = 0.8f),
    )
    Spacer(modifier = Modifier.width(MaterialTheme.spacings.medium))
}

/**
 * "Ends at": the wall-clock time the item ends at. It changes on the minute, so it only recomposes
 * then (#257): with the position while playing at a speed other than 1x, and on the minute while
 * paused.
 */
@Composable
private fun EndsAtText(remainingMs: () -> Long, playbackSpeed: Float) {
    val now = rememberNow()
    val timeFormat = rememberTimeFormat()
    val endsAtMinute by
        remember(remainingMs, playbackSpeed, now) {
            derivedStateOf {
                val endsAt =
                    System.currentTimeMillis() +
                        (remainingMs() / playbackSpeed.coerceAtLeast(0.1f)).toLong()
                endsAt / 60_000L
            }
        }
    Text(
        text =
            stringResource(
                PlayerR.string.player_ends_at,
                timeFormat.format(Date(endsAtMinute * 60_000L)),
            ),
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.copy(alpha = 0.8f),
    )
}

/**
 * CE (#131): the next episodes below the controls. Closed, it is only a header, so the controls
 * cover little of the video. Down from the buttons opens it with focus on the next episode; it
 * closes again when focus leaves it (Up) or with Back.
 */
@Composable
private fun QueueRow(
    queue: List<Item>,
    open: Boolean,
    focusRequester: FocusRequester,
    onClosed: () -> Unit,
    onPlay: (ItemId) -> Unit,
    onFocus: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(PlayerR.string.player_up_next),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White.copy(alpha = if (open) 1f else 0.7f),
            )
            if (!open) {
                Icon(
                    painter = painterResource(CoreR.drawable.ic_chevron_down),
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (open) {
            // Only closed on losing focus after having had it: focus arrives a frame after opening.
            var hadFocus by remember { mutableStateOf(false) }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                // The row clips at its edges: room for the focused card's ring and halo, offset so
                // the cards stay where they were.
                contentPadding =
                    PaddingValues(
                        horizontal = QUEUE_FOCUS_ROOM,
                        vertical = MaterialTheme.spacings.extraSmall,
                    ),
                modifier =
                    Modifier.offset(x = -QUEUE_FOCUS_ROOM)
                        .focusRestorer(focusRequester)
                        .onFocusChanged {
                            if (it.hasFocus) {
                                hadFocus = true
                            } else if (hadFocus) {
                                onClosed()
                            }
                        },
            ) {
                itemsIndexed(queue, key = { _, item -> item.id }) { index, item ->
                    QueueCard(
                        item = item,
                        onClick = { onPlay(item.id) },
                        onFocus = onFocus,
                        modifier =
                            if (index == 0) Modifier.focusRequester(focusRequester) else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun QueueCard(
    item: Item,
    onClick: () -> Unit,
    onFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = MaterialTheme.shapes.small),
        colors =
            ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
            ),
        border = ClickableSurfaceDefaults.border(focusedBorder = ephyraFocusedBorder()),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = ephyraFocusedGlow()),
        scale = ClickableSurfaceDefaults.scale(focusedScale = EphyraFocusScale),
        modifier = modifier.width(QUEUE_CARD_WIDTH).onFocusChanged { if (it.isFocused) onFocus() },
    ) {
        Column(modifier = Modifier.padding(MaterialTheme.spacings.extraSmall)) {
            Box {
                ItemPoster(
                    item = item,
                    direction = Direction.HORIZONTAL,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)),
                )
                ProgressBadge(
                    item = item,
                    modifier =
                        Modifier.align(Alignment.TopEnd).padding(MaterialTheme.spacings.extraSmall),
                )
            }
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.extraSmall))
            Text(
                // CE (#865): the tile hides an unwatched episode's name, so the caption does too.
                text = queueCaption(item, hidden = LocalSpoilers.current.hides(item)),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The clock in the top right while the controls are shown, in the device's 12/24-hour format. */
@Composable
private fun Clock() {
    val now = rememberNow()
    val timeFormat = rememberTimeFormat()
    Box(
        contentAlignment = Alignment.TopEnd,
        modifier =
            Modifier.fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent),
                    ),
                )
                .padding(
                    horizontal = MaterialTheme.spacings.default * 2,
                    vertical = MaterialTheme.spacings.large,
                ),
    ) {
        Text(
            text = timeFormat.format(Date(now)),
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
        )
    }
}

/** The seconds the still-watching prompt has left before [endsAtMs], never below 1. */
private fun stillWatchingSecondsLeft(endsAtMs: Long): Int =
    StillWatchingTracker.secondsLeft(endsAtMs, SystemClock.elapsedRealtime()).coerceAtLeast(1)

/**
 * "Are you still watching?", with the phone dialog's strings. The ViewModel owns the timeout and
 * closes the prompt itself; the countdown here only shows it. Back counts as Stop.
 */
@Composable
private fun StillWatchingDialog(endsAtMs: Long, onContinue: () -> Unit, onStop: () -> Unit) {
    // CE (#477): counts to the ViewModel's deadline, as the phone dialog does (#367). A count of
    // its own started at the full timeout when the prompt had fired while the app was away. It
    // stops at 1: the ViewModel closes the prompt at the deadline.
    val remaining by
        produceState(stillWatchingSecondsLeft(endsAtMs), endsAtMs) {
            while (true) {
                value = stillWatchingSecondsLeft(endsAtMs)
                val leftMs = endsAtMs - SystemClock.elapsedRealtime()
                if (leftMs <= 1_000L) break
                // To the next whole second before the deadline.
                delay((leftMs - 1L) % 1_000L + 1L)
            }
        }
    Dialog(onDismissRequest = onStop) {
        Surface(
            modifier = Modifier.width(560.dp),
            shape = RoundedCornerShape(12.dp),
            colors = SurfaceDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                modifier = Modifier.padding(MaterialTheme.spacings.large),
            ) {
                Text(
                    text = stringResource(PlayerR.string.still_watching_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(PlayerR.string.still_watching_message, remaining),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val focusRequester = remember { FocusRequester() }
                LaunchedEffect(Unit) { focusWhenReady(focusRequester) }
                Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium)) {
                    Button(
                        onClick = onContinue,
                        modifier = Modifier.focusRequester(focusRequester),
                    ) {
                        Text(text = stringResource(PlayerR.string.still_watching_continue))
                    }
                    Button(onClick = onStop) {
                        Text(text = stringResource(PlayerR.string.still_watching_pause))
                    }
                }
            }
        }
    }
}

/** The wall-clock time, updated on the minute. Only ticks while it is composed. */
@Composable
private fun rememberNow(): Long {
    val now by
        produceState(System.currentTimeMillis()) {
            while (true) {
                delay(60_000L - System.currentTimeMillis() % 60_000L)
                value = System.currentTimeMillis()
            }
        }
    return now
}

/** The device's short time format, which follows its 12/24-hour setting. */
@Composable
private fun rememberTimeFormat(): java.text.DateFormat {
    val context = LocalContext.current
    return remember(context) { DateFormat.getTimeFormat(context) }
}

/** `S01E06 – Title`, or `S01E06–E07 – Title` for a double episode; just the name for a movie. */
internal fun episodeLine(season: Int?, episode: Int?, episodeEnd: Int?, name: String): String {
    if (season == null || episode == null) return name
    return "${episodeNumber(season, episode, episodeEnd)} – $name"
}

/** `S01E06`, or `S01E06–E07` for a double episode. */
private fun episodeNumber(season: Int, episode: Int, episodeEnd: Int?): String =
    if (episodeEnd == null) "S%02dE%02d".format(Locale.ROOT, season, episode)
    else "S%02dE%02d–E%02d".format(Locale.ROOT, season, episode, episodeEnd)

/**
 * The caption under a tile of the queue: [episodeLine], or only the episode's number while [hidden]
 * (Hide spoilers, #865), as the episode list shows a hidden episode.
 */
internal fun queueCaption(item: Item, hidden: Boolean): String =
    when {
        item !is Episode -> item.name
        hidden -> episodeNumber(item.parentIndexNumber, item.indexNumber, item.indexNumberEnd)
        else ->
            episodeLine(item.parentIndexNumber, item.indexNumber, item.indexNumberEnd, item.name)
    }

@Composable
private fun ControlButton(
    icon: Int,
    contentDescription: String?,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
    onFocus: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier =
            Modifier.focusRequester(focusRequester).onFocusChanged { if (it.isFocused) onFocus() },
    ) {
        Icon(painter = painterResource(id = icon), contentDescription = contentDescription)
    }
}

private data class SeekIndicator(val targetMs: Long, val forward: Boolean)

/** CE (#1216): a new instance per press, so the same text shown twice restarts its timer. */
private class TrackLabel(val text: String)

@Composable
private fun TrackLabelView(label: TrackLabel, modifier: Modifier) {
    Text(
        text = label.text,
        style = MaterialTheme.typography.titleMedium,
        color = Color.White,
        modifier =
            modifier
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(24.dp))
                .padding(
                    horizontal = MaterialTheme.spacings.medium,
                    vertical = MaterialTheme.spacings.small,
                ),
    )
}

/** CE (#1216): the assigned buttons, from the preferences the TV settings write. */
private fun readRemoteButtons(appPreferences: AppPreferences): TvRemoteButtons =
    TvRemoteButtons.of(
        mapOf(
                TvRemoteAction.NEXT_AUDIO to appPreferences.playerTvButtonNextAudio,
                TvRemoteAction.NEXT_SUBTITLE to appPreferences.playerTvButtonNextSubtitle,
                TvRemoteAction.TOGGLE_SUBTITLES to appPreferences.playerTvButtonToggleSubtitles,
                TvRemoteAction.AUDIO_MENU to appPreferences.playerTvButtonAudioMenu,
                TvRemoteAction.SUBTITLE_MENU to appPreferences.playerTvButtonSubtitleMenu,
            )
            .mapValues { (_, preference) -> appPreferences.getValue(preference) },
    )

@Composable
private fun SeekIndicatorView(indicator: SeekIndicator, durationMs: Long, modifier: Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(24.dp))
                .padding(
                    horizontal = MaterialTheme.spacings.medium,
                    vertical = MaterialTheme.spacings.small,
                ),
    ) {
        Icon(
            painter =
                painterResource(
                    if (indicator.forward) CoreR.drawable.ic_fast_forward
                    else CoreR.drawable.ic_rewind,
                ),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(MaterialTheme.spacings.small))
        Text(
            text = "${formatTime(indicator.targetMs)} / ${formatTime(durationMs)}",
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
        )
    }
}

@Composable
private fun SkipButton(stringRes: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    // CE (#271): a pill with the Ephyra focus ring (VISION §5), like the other player buttons.
    Button(onClick = onClick, modifier = modifier, border = ephyraButtonBorder()) {
        Icon(
            painter = painterResource(id = CoreR.drawable.ic_skip_forward),
            contentDescription = null,
        )
        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        Text(text = stringResource(stringRes))
    }
}

/** `m:ss`, or `h:mm:ss` from an hour. */
internal fun formatTime(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/** An element that appears with the controls may not be laid out yet: retry for a few frames. */
private suspend fun focusWhenReady(requester: FocusRequester) {
    repeat(10) {
        if (requester.requestFocus()) return
        delay(16)
    }
}

private const val CONTROLS_HIDE_MS = 5_000L
private const val SEEK_INDICATOR_MS = 1_000L
private const val TRACK_LABEL_MS = 2_000L
private const val AUDIO_CYCLE_SETTLE_MS = 800L
private val QUEUE_CARD_WIDTH = 200.dp
private val QUEUE_FOCUS_ROOM = 24.dp

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
