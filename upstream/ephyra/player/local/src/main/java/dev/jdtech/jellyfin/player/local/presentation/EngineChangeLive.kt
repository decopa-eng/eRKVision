package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.engine.EngineChangePlaybackState
import dev.jdtech.jellyfin.player.local.engine.EngineChangeStaging
import dev.jdtech.jellyfin.player.local.engine.PlayerEngine
import dev.jdtech.jellyfin.player.local.engine.PlayerEngineConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import timber.log.Timber

/**
 * Live diagnostic recovery path, reachable only from debuggable PlayerViewModel instances.
 * One direct silent FHD Main10 SDR movie, no output/audio/sidecar ambiguity, no automatic resume.
 * The measured emulator gap nominates this scope; it does not establish real device acceptance.
 */
internal class EngineChangeLive(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private val admission = EngineChangeAdmission()
    private var generation = 0L
    private var attempted = false
    private var closed = false
    private var job: Job? = null
    private var activeError: PlaybackException? = null

    fun invalidate() {
        generation++
        admission.invalidate()
        val old = job
        job = null
        // Keep notification ownership until the cancelled job has completed cleanup.
        old?.cancel()
    }

    fun close() {
        closed = true
        activeError = null
        admission.close()
        invalidate()
    }

    fun start(
        error: PlaybackException,
        owner: PlaybackEngineOwner,
        item: PlayerItem,
        session: MediaSession,
        replacement: PlayerEngine,
        config: PlayerEngineConfig,
        subtitleDelayMs: Int,
        playlist: PlaylistManager,
        callbacks: PlaybackCallbackOwner,
        surface: PlaybackSurfaceOwner<Player>,
        sessions: PlayerMediaSessions,
        stillCurrent: () -> Boolean,
        buildItem: (PlayerItem) -> MediaItem,
        refresh: (PlayerItem) -> Unit,
        closeSession: () -> Unit,
        failed: () -> Unit,
    ): Boolean {
        if (closed || !scope.isActive) return false
        if (activeError != null) {
            if (activeError === error && stillCurrent()) return true
            // A different or no-longer-current error returns to normal error handling.
            activeError = null
            invalidate()
        }
        if (attempted || owner.engineId != PlayerEngineId.EXOPLAYER ||
            replacement.id != PlayerEngineId.MPV || !owner.enginePlayer.isCurrentVideoDecoderFailure(error) ||
            !playlist.hasSilentMain10Source(item) || item.seriesId != null || item.streamCap == null ||
            item.isTranscoded || item.playSessionId != null || item.externalSubtitles.isNotEmpty() ||
            !stillCurrent()
        ) return false
        val original = owner.player
        val current = original.currentMediaItem ?: return false
        val local = current.localConfiguration ?: return false
        if (local.uri.toString() != item.mediaSourceUri || local.drmConfiguration != null ||
            local.subtitleConfigurations.isNotEmpty() || local.uri.scheme !in setOf("http", "https") ||
            !hasSilentVideoInventory(original, candidate = false)
        ) return false
        val identity = EngineChangeAdmission.Identity(item.itemId.asString(), item.mediaSourceId.asString(), ++generation)
        val snapshot = EngineChangePlaybackState.capture(original, identity, subtitleDelayMs, true) ?: return false
        if (!admission.bind(identity)) return false
        attempted = true
        fun owns() = !closed && generation == identity.generation && stillCurrent() &&
            original.playerError === error && hasSilentVideoInventory(original, candidate = false)
        val observed = { identity.takeIf { owns() } }
        return launchRecovery(
            error,
            errorStillCurrent = {
                stillCurrent() && original.currentMediaItem == current && original.playerError === error
            },
            failed = failed,
        ) {
            var nextItem: PlayerItem? = null
            EngineChangeTransaction(admission).execute(
                original, snapshot, EngineChangeAdmission.Eligibility(
                    PlayerEngineId.EXOPLAYER, true, true, true, true, true, true, false,
                ), observed, ::owns,
                resolve = {
                    playlist.prepareDirectEngineChangeItem(item,
                        PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false), snapshot.positionMs, null,
                        requireSilentMain10Sdr = true)?.also { nextItem = it }?.let(buildItem)
                },
                prepare = { attempt, captured, expected ->
                    EngineChangeStaging().prepare(admission, attempt, captured, expected, replacement,
                        config, observed, { hasSilentVideoInventory(it, candidate = true) }, 1000L)
                },
                transfer = { lifetime, valid ->
                    owner.transferPaused(original, lifetime, callbacks, surface, sessions, session, valid)
                },
                refresh = { _, _ -> nextItem?.let { refresh(it); true } ?: false },
                // Controller pause while already paused cannot be distinguished reliably. Do not
                // resume automatically in this diagnostic; the user explicitly presses Play.
                canResume = { false },
                closeSession = closeSession,
            )
        }
    }

    /**
     * Keep the intercepted error owned through cancellation and resource cleanup.
     * Completion dispatch is on the application thread, including cancellation before
     * the coroutine body starts. A newer error or a closed session revokes the notice.
     */
    internal fun launchRecovery(
        error: PlaybackException,
        errorStillCurrent: () -> Boolean,
        failed: () -> Unit,
        execute: suspend () -> EngineChangeTransaction.Outcome,
    ): Boolean {
        if (closed || !scope.isActive || activeError != null) return false
        activeError = error
        var outcome: EngineChangeTransaction.Outcome? = null
        val nextJob = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            try {
                outcome = execute()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Timber.e("Engine diagnostic preflight failed: %s", failure.javaClass.simpleName)
            }
        }
        job = nextJob
        nextJob.invokeOnCompletion {
            scope.launch(dispatcher) {
                if (closed || activeError !== error) return@launch
                activeError = null
                job = null
                when (outcome) {
                    EngineChangeTransaction.Outcome.Committed -> Unit
                    EngineChangeTransaction.Outcome.SessionClosed ->
                        Timber.w("Engine diagnostic closed a partially transferred session")
                    else -> if (errorStillCurrent()) failed()
                }
            }
        }
        nextJob.start()
        return true
    }
}

/** Require actual complete single-video inventories on both engines, not absent audio guesses. */
internal fun hasSilentVideoInventory(player: Player, candidate: Boolean): Boolean {
    val group = player.currentTracks.groups.singleOrNull() ?: return false
    if (group.type != C.TRACK_TYPE_VIDEO || group.length != 1) return false
    val format = group.getTrackFormat(0)
    val validMime = if (candidate) format.sampleMimeType == "video/hevc"
        else format.sampleMimeType == MimeTypes.VIDEO_H265
    return validMime && format.width == 1920 && format.height == 1080 &&
        (!candidate || (group.isTrackSelected(0) && group.isTrackSupported(0)))
}
