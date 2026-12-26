package dev.jdtech.jellyfin.core.presentation.household

import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdMediaKey
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.uuid.Uuid
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal data class LocalDocumentSelection(
    val profileId: String,
    val uri: Uri,
    val subtitleUri: Uri? = null,
    val preferTurkishLegacy: Boolean = false,
    val archiveZip: Boolean = false,
    val audioChoice: LocalAudioChoice? = null,
)

internal fun localDocumentKey(uriText: String): HouseholdMediaKey {
    val hash = MessageDigest.getInstance("SHA-256").digest(uriText.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return HouseholdMediaKey("local-document", hash)
}

@OptIn(UnstableApi::class)
@Composable
internal fun LocalDocumentPlayback(
    selection: LocalDocumentSelection,
    service: HouseholdProfileService,
    createPlayer: (CoroutineScope, () -> Long, () -> Long) -> Player,
    importLocalSubtitle: suspend (Uri, File, Boolean) -> ExternalSubtitle?,
    pipEnabled: Boolean,
    analyzeLocalSubtitle: AnalyzeLocalSubtitle?,
    translateLocalSubtitle: TranslateLocalSubtitle?,
    correctLocalSubtitleDrift: CorrectLocalSubtitleDrift?,
    prepareLocalZipSubtitle: PrepareLocalZipSubtitle? = null,
    bindDisplay: ((Player, Lifecycle) -> AutoCloseable)? = null,
    createAudioPreviewSession: ((CoroutineScope, () -> Long, () -> Long) -> LocalAudioPreviewSession)? = null,
    onClose: () -> Unit,
) {
    val pip = rememberLocalPip(pipEnabled)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val resolver = context.contentResolver
    val subtitleRoot = remember(selection) { File(context.cacheDir, "erkvision-local-subtitles/" + Uuid.random()) }
    val access = remember(resolver) { LocalDocumentAccess(resolver) }
    val media = remember(selection.uri) { localDocumentKey(selection.uri.toString()) }
    val timing = remember(selection) { LocalSubtitleTiming() }
    var subtitleDelayMs by remember(selection) { mutableStateOf(0L) }
    val playerResult = remember(selection) {
        runCatching {
            if (selection.audioChoice == null) LocalAudioPreviewSession(createPlayer(scope, timing::delayUs, timing::durationUs), null)
            else requireNotNull(createAudioPreviewSession)(scope, timing::delayUs, timing::durationUs)
        }
    }
    val session = playerResult.getOrNull()
    val player = session?.player
    val displayBinding = remember(player) { AtomicReference<AutoCloseable?>(null) }
    var presentation by remember(player) { mutableStateOf(LocalPresentationSettings()) }
    var savedPresentation by remember(player) { mutableStateOf<LocalPresentationSettings?>(null) }
    var presentationSaving by remember(player) { mutableStateOf(false) }
    var presentationSaveFailed by remember(player) { mutableStateOf(false) }
    var importedSubtitle by remember(selection) { mutableStateOf<ExternalSubtitle?>(null) }
    var subtitleImportFailed by remember(selection) { mutableStateOf(false) }
    var displayTitle by remember(selection.uri) { mutableStateOf<String?>(null) }
    var renderState by remember(player, selection) { mutableStateOf(LocalRenderState.AWAITING) }
    var videoSize by remember(player) { mutableStateOf(VideoSize.UNKNOWN) }
    var favorite by remember(player) { mutableStateOf<Boolean?>(null) }
    var favoriteBusy by remember(player) { mutableStateOf(false) }
    var favoriteFailed by remember(player) { mutableStateOf(false) }
    var reopenAllowed by remember(player) { mutableStateOf(false) }
    var grantBusy by remember(player) { mutableStateOf(false) }
    var grantFailed by remember(player) { mutableStateOf(false) }
    var saveFailed by remember(player, selection) { mutableStateOf(false) }
    var closing by remember(player, selection) { mutableStateOf(false) }
    val saveLock = remember(player, selection) { Mutex() }
    // Scope the experimental ZIP request to this exact local playback composition.
    val archiveCurrent = remember(selection) { AtomicBoolean(true) }
    val archiveLease = remember(selection) { AtomicReference<ZipPlaybackRootLease?>(null) }
    val archiveReleased = remember(player, selection) { CompletableDeferred<Boolean>() }
    var archiveAttached by remember(selection) { mutableStateOf(false) }
    var archiveChoice by remember(selection) { mutableStateOf<LocalZipChoiceRequest?>(null) }

    suspend fun chooseArchive(names: List<String>): Int? = withContext(Dispatchers.Main.immediate) {
        currentCoroutineContext().ensureActive()
        require(archiveCurrent.get() && service.canAccess(selection.profileId))
        val request = LocalZipChoiceRequest(names.toList(), CompletableDeferred())
        archiveChoice = request
        try {
            request.answer.await().also {
                currentCoroutineContext().ensureActive()
                require(archiveCurrent.get() && service.canAccess(selection.profileId))
            }
        } finally {
            if (archiveChoice === request) archiveChoice = null
        }
    }

    LaunchedEffect(selection.uri, resolver) {
        // Query only the user-selected document's display name, not a filesystem path.
        displayTitle = try {
            withContext(Dispatchers.IO) {
                resolver.query(selection.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) {
                        cursor.getString(index)?.filterNot { it.isISOControl() }?.trim()?.take(180)
                            ?.takeIf { it.isNotBlank() && !it.contains("://") && !it.contains('/') && !it.contains('\\') }
                    } else null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    fun failRender(reason: LocalRenderFailure, errorCode: Int? = null) {
        val next = renderState.fail(reason)
        if (next != renderState) {
            renderState = next
            // Numeric code and fixed reason only; never log a URI, title, exception message or credentials.
            Timber.w("Local playback failure: reason=%s code=%s", reason.name, errorCode?.toString() ?: "unknown")
        }
    }

    suspend fun checkpoint() {
        saveLock.withLock {
            if (player == null || !renderState.canRecord || player.playerError != null) return@withLock
            val ended = player.playbackState == Player.STATE_ENDED
            val position = if (ended) 0L else player.currentPosition.coerceAtLeast(0L)
            try {
                service.recordPlayback(selection.profileId, media, position, ended, displayTitle)
                saveFailed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed = true
            }
        }
    }

    fun close() {
        if (closing || favoriteBusy || grantBusy || presentationSaving) return
        closing = true
        if (selection.archiveZip && !archiveAttached) {
            archiveCurrent.set(false)
            archiveChoice?.answer?.complete(null)
        }
        player?.pause()
        scope.launch {
            checkpoint()
            if (saveFailed) closing = false else onClose()
        }
    }

    fun toggleFavorite() {
        val previous = favorite ?: return
        if (favoriteBusy || closing) return
        favoriteBusy = true
        favoriteFailed = false
        scope.launch {
            try {
                saveLock.withLock {
                    val updated = service.setFavorite(selection.profileId, media, !previous, displayTitle)
                    favorite = updated.viewing.single {
                        it.profileId == selection.profileId && it.media == media
                    }.favorite
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                favoriteFailed = true
            } finally {
                favoriteBusy = false
            }
        }
    }

    fun rememberAccess() {
        if (!renderState.canRecord || player == null || player.playerError != null || grantBusy || closing || reopenAllowed) return
        grantBusy = true
        grantFailed = false
        scope.launch {
            var newlyRetained = false
            try {
                saveLock.withLock {
                    if (!renderState.canRecord || player.playerError != null || closing) return@withLock
                    // Create/preserve the viewing record before opt-in. No URI enters the snapshot.
                    val ended = player.playbackState == Player.STATE_ENDED
                    service.recordPlayback(selection.profileId, media, if (ended) 0L else player.currentPosition.coerceAtLeast(0L), ended, displayTitle)
                    newlyRetained = access.retain(selection.uri)
                    service.setReopenAllowed(selection.profileId, media, true)
                    reopenAllowed = true
                }
            } catch (e: CancellationException) {
                // The opt-in transaction may already be committed; do not revoke its grant on cancellation.
                throw e
            } catch (_: Exception) {
                if (newlyRetained) runCatching { access.release(selection.uri) }
                grantFailed = true
            } finally {
                grantBusy = false
            }
        }
    }

    fun savePresentation() {
        if (closing || presentationSaving || savedPresentation == null || presentation == savedPresentation) return
        val requested = presentation
        presentationSaving = true
        presentationSaveFailed = false
        scope.launch {
            try {
                val updated = service.setPresentation(selection.profileId, requested)
                savedPresentation = updated.profiles.single { it.id == selection.profileId }.presentation
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                presentationSaveFailed = true
            } finally {
                presentationSaving = false
            }
        }
    }

    var audioObservation by remember(selection, session) {
        mutableStateOf(localAudioObservation(selection.audioChoice, null))
    }
    // The adapter reports historical nonempty PCM since its last flush, not
    // current audibility. Read only for the visible explicit preview session.
    LaunchedEffect(session, selection, lifecycle, closing, pip.active, renderState.failure) {
        if (selection.audioChoice == null || closing || pip.active || renderState.failure != null) {
            audioObservation = localAudioObservation(selection.audioChoice, null)
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (true) {
                    audioObservation = readLocalAudioObservation(selection.audioChoice, session?.processedSinceFlush)
                    delay(500)
                }
            } finally {
                audioObservation = localAudioObservation(selection.audioChoice, null)
            }
        }
    }

    BackHandler(enabled = !pip.active) { close() }

    if (player != null) {
        // An optional TV-only adapter is created only after the first frame.
        // Its separate effect is removed on terminal failure/close; the adapter
        // also observes lifecycle and player release for independent cleanup.
        DisposableEffect(player, lifecycle, renderState.canRecord, closing) {
            val display = if (renderState.canRecord && !closing && bindDisplay != null)
                runCatching { bindDisplay(player, lifecycle) }.getOrNull() else null
            displayBinding.set(display)
            onDispose {
                if (display != null && displayBinding.compareAndSet(display, null))
                    runCatching { display.close() }
            }
        }
        DisposableEffect(player, lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    if (selection.archiveZip && !archiveAttached) {
                        archiveCurrent.set(false)
                        archiveChoice?.answer?.complete(null)
                        onClose()
                    }
                    player.pause()
                    scope.launch { checkpoint() }
                }
            }
            val listener = object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (!closing) renderState = renderState.firstFrame()
                }

                override fun onPlayerError(error: PlaybackException) {
                    failRender(LocalRenderFailure.PLAYER_ERROR, error.errorCode)
                }

                override fun onVideoSizeChanged(size: VideoSize) {
                    videoSize = size
                }

                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    timing.updateDurationMs(player.duration)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    timing.updateDurationMs(player.duration)
                    if (playbackState == Player.STATE_ENDED && renderState.canRecord) {
                        scope.launch { checkpoint() }
                    }
                }
            }
            player.addListener(listener)
            lifecycle.addObserver(observer)
            onDispose {
                archiveCurrent.set(false)
                archiveChoice?.answer?.complete(null)
                player.removeListener(listener)
                lifecycle.removeObserver(observer)
                // Restore the mode before release, independent of Compose effect disposal order.
                runCatching { displayBinding.getAndSet(null)?.close() }
                var released = false
                try {
                    player.release()
                    released = true
                } finally {
                    archiveReleased.complete(released)
                }
            }
        }
        LaunchedEffect(player, selection) {
            try {
                require(service.canAccess(selection.profileId)) { "Profile is locked" }
                val snapshot = service.snapshot()
                if (selection.audioChoice != null) {
                    val profile = snapshot.profiles.singleOrNull { it.id == selection.profileId }
                    require(localAudioResultAllowed(selection.profileId, snapshot.activeId,
                        profile?.let(service::isAccessible) == true, true)) { "Audio preview profile changed" }
                }
                val profilePresentation = snapshot.profiles.single { it.id == selection.profileId }.presentation
                presentation = profilePresentation
                savedPresentation = profilePresentation
                val previous = snapshot.viewing.firstOrNull {
                    it.profileId == selection.profileId && it.media == media
                }
                favorite = previous?.favorite ?: false
                reopenAllowed = previous?.reopenAllowed == true && runCatching { access.find(media) != null }.getOrDefault(false)
                val item = MediaItem.Builder().setUri(selection.uri)
                val external = selection.subtitleUri?.let { uri ->
                    try {
                        if (selection.archiveZip) {
                            val prepare = requireNotNull(prepareLocalZipSubtitle)
                            withContext(Dispatchers.IO) {
                                // Store ownership before the dispatcher handoff:
                                // cancellation after open still has a known lease.
                                val lease = ZipPlaybackRootLease.open(context.cacheDir.toPath(), subtitleRoot.toPath())
                                archiveLease.set(lease)
                            }
                            prepare(uri, subtitleRoot, BooleanSupplier { archiveCurrent.get() }, ::chooseArchive)
                        } else {
                            importLocalSubtitle(uri, subtitleRoot, selection.preferTurkishLegacy).also { subtitleImportFailed = it == null }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        subtitleImportFailed = true
                        null
                    }
                }
                if (selection.archiveZip) {
                    currentCoroutineContext().ensureActive()
                    require(service.canAccess(selection.profileId)) { "Profile is locked" }
                    currentCoroutineContext().ensureActive()
                    require(archiveCurrent.get() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                }
                importedSubtitle = external
                if (external != null) {
                    item.setSubtitleConfigurations(listOf(
                        MediaItem.SubtitleConfiguration.Builder(external.uri)
                            .setMimeType(external.mimeType)
                            .setId("erkvision-local-sidecar")
                            .setLabel(context.getString(R.string.erk_sidecar_track))
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build(),
                    ))
                }
                if (player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) {
                    player.trackSelectionParameters = localTurkishSubtitlePreference(
                        player.trackSelectionParameters,
                        hasExplicitSidecar = external != null,
                    )
                }
                if (selection.archiveZip) archiveAttached = true
                player.setMediaItem(item.build(), previous?.positionMs ?: 0L)
                player.prepare()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) player.play()
                // Do not charge the first-frame budget while the user is away or playback
                // is paused. Lifecycle and play-intent transitions settle the active interval.
                val firstFrameBudget = LocalFirstFrameBudget()
                val frameEvents = Channel<Unit>(Channel.CONFLATED)
                fun updateBudget() {
                    firstFrameBudget.setActive(
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && player.playWhenReady,
                        SystemClock.elapsedRealtime(),
                    )
                    frameEvents.trySend(Unit)
                }
                val budgetObserver = LifecycleEventObserver { _, _ -> updateBudget() }
                val budgetListener = object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = updateBudget()
                    override fun onRenderedFirstFrame() { frameEvents.trySend(Unit) }
                    override fun onPlayerError(error: PlaybackException) { frameEvents.trySend(Unit) }
                }
                player.addListener(budgetListener)
                try {
                    lifecycle.addObserver(budgetObserver)
                    updateBudget()
                    while (renderState == LocalRenderState.AWAITING && player.playerError == null) {
                        val remaining = firstFrameBudget.remainingActiveMs(SystemClock.elapsedRealtime())
                        if (remaining == 0L) break
                        // No periodic wakeups while stopped/paused. The conflated channel
                        // retains a transition arriving before the receiver suspends.
                        if (remaining == null) frameEvents.receive()
                        else withTimeoutOrNull(remaining) { frameEvents.receive() }
                    }
                } finally {
                    lifecycle.removeObserver(budgetObserver)
                    player.removeListener(budgetListener)
                    frameEvents.close()
                }
                val rendered = renderState.canRecord && player.playerError == null
                if (!rendered) {
                    val error = player.playerError
                    if (error != null) failRender(LocalRenderFailure.PLAYER_ERROR, error.errorCode)
                    else failRender(LocalRenderFailure.FIRST_FRAME_TIMEOUT)
                    player.pause()
                }
                while (renderState.canRecord) {
                    delay(10_000)
                    val error = player.playerError
                    if (error != null) {
                        failRender(LocalRenderFailure.PLAYER_ERROR, error.errorCode)
                        break
                    }
                    checkpoint()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failRender(LocalRenderFailure.SETUP_ERROR)
            } finally {
                if (selection.subtitleUri != null) {
                    // Read composition state on Main before switching dispatcher.
                    val waitForRelease = selection.archiveZip && archiveAttached
                    withContext(NonCancellable + Dispatchers.IO) {
                        // Do not delete a potentially live sidecar if release throws.
                        // A failed-release root is retained for later safe recovery.
                        if (selection.archiveZip) {
                            val released = !waitForRelease || archiveReleased.await()
                            archiveLease.get()?.finish(released)
                        } else subtitleRoot.deleteRecursively()
                    }
                }
            }
        }
    }

    archiveChoice?.let { request ->
        LocalZipSubtitleChoice(request)
    }

    // The activity is edge-to-edge; keep the Close control out of system bars and cutouts.
    Column(if (pip.active) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding()) {
        if (!pip.active) {
            Button(onClick = ::close, enabled = !closing && !favoriteBusy && !grantBusy && !presentationSaving, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.erk_local_close))
            }
            displayTitle?.let { Text(it, Modifier.padding(horizontal = 8.dp)) }
            selection.audioChoice?.let { choice ->
                Text(stringResource(if (choice == LocalAudioChoice.NIGHT) R.string.erk_audio_preview_night_requested else R.string.erk_audio_preview_centre_requested), Modifier.padding(horizontal = 8.dp))
                val observationLabel = when (audioObservation) {
                    LocalAudioObservation.OBSERVED -> R.string.erk_audio_preview_observed
                    LocalAudioObservation.NOT_OBSERVED -> R.string.erk_audio_preview_not_observed
                    else -> R.string.erk_audio_preview_evidence_unavailable
                }
                Text(stringResource(observationLabel), Modifier.padding(horizontal = 8.dp))
                Text(stringResource(R.string.erk_audio_preview_limit), Modifier.padding(horizontal = 8.dp))
            }
            if (subtitleImportFailed) Text(stringResource(R.string.erk_sidecar_error), Modifier.padding(8.dp))
            if (player == null || renderState.failure != null) {
                Text(stringResource(R.string.erk_local_error), Modifier.padding(16.dp))
                localDecoderErrorLabel(player?.playerError?.errorCode)?.let { label ->
                    Text(stringResource(label), Modifier.padding(horizontal = 16.dp))
                }
            }
            if (saveFailed) {
                Text(stringResource(R.string.erk_local_save_error), Modifier.padding(16.dp))
                Button(onClick = onClose) { Text(stringResource(R.string.erk_local_exit_without_save)) }
            }
            if (player != null) {
                if (pip.available && renderState.canRecord &&
                    localPipRatio(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio) != null) {
                    androidx.compose.material3.TextButton(
                        enabled = !closing && renderState.canRecord && !saveFailed && !favoriteBusy && !grantBusy && !presentationSaving &&
                            player.playerError == null && player.playbackState != Player.STATE_ENDED,
                        onClick = { pip.enter(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio) },
                    ) { Text(stringResource(R.string.erk_local_pip)) }
                    if (pip.failed) Text(stringResource(R.string.erk_local_pip_failed), Modifier.padding(8.dp))
                }
                val selectedFavorite = favorite
                if (selectedFavorite != null) {
                    Button(
                        onClick = ::toggleFavorite,
                        enabled = !favoriteBusy && !closing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(if (selectedFavorite) R.string.erk_local_unfavorite else R.string.erk_local_favorite))
                    }
                }
                if (favoriteFailed) Text(stringResource(R.string.erk_local_favorite_error), Modifier.padding(8.dp))
                if (renderState.canRecord && videoSize.width > 0 && videoSize.height > 0) {
                    Text(stringResource(R.string.erk_local_first_frame, videoSize.width, videoSize.height), Modifier.padding(8.dp))
                }
                if (renderState.canRecord && !reopenAllowed) {
                    androidx.compose.material3.TextButton(onClick = ::rememberAccess, enabled = !grantBusy && !closing) {
                        Text(stringResource(R.string.erk_local_remember_access))
                    }
                }
                if (reopenAllowed) Text(stringResource(R.string.erk_local_access_saved), Modifier.padding(horizontal = 8.dp))
                if (grantFailed) Text(stringResource(R.string.erk_local_access_error), Modifier.padding(horizontal = 8.dp))
                Text(stringResource(R.string.erk_local_output_unverified), Modifier.padding(8.dp))
                LocalTrackControls(player, subtitleDelayMs) { requested ->
                    subtitleDelayMs = timing.setDelayMs(requested)
                }
                val sidecar=importedSubtitle
                if (renderState.canRecord && !closing && sidecar != null && analyzeLocalSubtitle != null) {
                    LocalAutoSubtitleControl(player,selection.uri,sidecar,subtitleDelayMs,analyzeLocalSubtitle,
                        canAccess={service.canAccess(selection.profileId)},
                        onChange={subtitleDelayMs=timing.setDelayMs(it)})
                }
                if (renderState.canRecord && !closing && sidecar != null && correctLocalSubtitleDrift != null) {
                    LocalSubtitleDriftControl(player,selection.uri,sidecar,subtitleRoot,
                        correct = { uri, source, tracks, duration, root, progress ->
                            if (selection.archiveZip) requireNotNull(archiveLease.get()).withWriter {
                                correctLocalSubtitleDrift(uri, source, tracks, duration, root, progress)
                            } else correctLocalSubtitleDrift(uri, source, tracks, duration, root, progress)
                        }, canAccess={service.canAccess(selection.profileId)})
                }
                if (renderState.canRecord && !closing && sidecar != null && translateLocalSubtitle != null) {
                    LocalTranslationControl(player,sidecar,subtitleRoot,
                        translate = { source, root, progress ->
                            if (selection.archiveZip) requireNotNull(archiveLease.get()).withWriter {
                                translateLocalSubtitle(source, root, progress)
                            } else translateLocalSubtitle(source, root, progress)
                        },
                        canAccess={service.canAccess(selection.profileId)})
                }
                LocalPresentationControls(
                    player = player,
                    settings = presentation,
                    onSettingsChange = { presentation = it; presentationSaveFailed = false },
                    savedSettings = savedPresentation,
                    saving = presentationSaving,
                    saveFailed = presentationSaveFailed,
                    onSave = ::savePresentation,
                )
                LocalAudioDiagnostics(player)
            }
        }
        // Retain the same PlayerView composition while entering/leaving PiP.
        if (player != null) {
            AndroidView(
                factory = { context -> PlayerView(context).apply { this.player = player } },
                modifier = Modifier.fillMaxWidth().weight(1f),
                update = { view ->
                    view.player = player
                    presentation.applyTo(view)
                    view.useController = !pip.active
                    if (pip.active) view.hideController()
                },
                onRelease = { it.player = null },
            )
        }
    }
}
