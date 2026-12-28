package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import dev.jdtech.jellyfin.player.local.engine.EngineChangePlaybackState
import dev.jdtech.jellyfin.player.local.engine.EngineLifetime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * One bounded engine-change transaction on the owning application thread. The live caller
 * must supply independently established source/output/inventory eligibility and a generation
 * invalidated by every load, seek, selection, stream rebuild or session close. This class
 * does not invent those facts or enable fallback.
 */
internal class EngineChangeTransaction(
    private val admission: EngineChangeAdmission,
    private val resolveTimeoutMs: Long = 10_000L,
) {
    init { require(resolveTimeoutMs in 1L..30_000L) }

    enum class Outcome { Rejected, Superseded, Failed, Committed, SessionClosed }

    /**
     * prepare must return an exclusively owned, verified paused lifetime (normally
     * EngineChangeStaging.prepare after exact direct-source negotiation).
     * transfer consumes that lifetime on every return and must use PlaybackEngineOwner.
     * refresh must synchronously publish the new item/report/controls before resume.
     * closeSession must synchronously attempt ordered control-plane/session cleanup.
     */
    suspend fun execute(
        original: Player,
        snapshot: EngineChangePlaybackState,
        eligibility: EngineChangeAdmission.Eligibility,
        observed: () -> EngineChangeAdmission.Identity?,
        policyStillValid: () -> Boolean,
        resolve: suspend () -> MediaItem?,
        prepare: suspend (EngineChangeAdmission.Attempt, EngineChangePlaybackState, MediaItem) -> EngineLifetime?,
        transfer: (EngineLifetime, () -> Boolean) -> PlaybackEngineOwner.Transfer,
        refresh: (MediaItem, Player) -> Boolean,
        canResume: (Player) -> Boolean,
        closeSession: () -> Unit,
    ): Outcome {
        val identity = snapshot.identity
        val originalItem = original.currentMediaItem ?: return Outcome.Rejected
        fun current(): Boolean =
            observed() == identity && policyStillValid() &&
                original.currentMediaItem == originalItem &&
                original.currentPosition == snapshot.positionMs &&
                original.playbackParameters.speed == snapshot.speed
        if (!current() || originalItem.mediaId != identity.itemId.asString() ||
            original.playWhenReady != snapshot.playWhenReady ||
            original.mediaItemCount != 1 || original.currentMediaItemIndex != 0
        ) return Outcome.Rejected
        currentCoroutineContext().ensureActive()
        val attempt = admission.reserve(identity, eligibility) ?: return Outcome.Rejected
        var candidate: EngineLifetime? = null
        var irreversible = false
        fun owns() = current() && !original.playWhenReady && !original.isPlaying
        fun pending() = owns() && admission.isPending(attempt, identity)
        fun close(): Outcome {
            try {
                closeSession()
            } catch (error: Exception) {
                Timber.e("Engine change session cleanup failed: %s", error.javaClass.simpleName)
            }
            return Outcome.SessionClosed
        }
        try {
            // The old player is already in its decoder-error path. Do not resume a failed
            // or superseded old engine automatically; the caller owns normal error handling.
            original.playWhenReady = false
            if (!pending()) return Outcome.Superseded
            val replacement = withTimeoutOrNull(resolveTimeoutMs) { resolve() }
                ?: return if (pending()) Outcome.Failed else Outcome.Superseded
            currentCoroutineContext().ensureActive()
            if (!pending()) return Outcome.Superseded
            if (replacement.mediaId != identity.itemId.asString()) return Outcome.Failed
            candidate = prepare(attempt, snapshot, replacement)
                ?: return if (owns()) Outcome.Failed else Outcome.Superseded
            currentCoroutineContext().ensureActive()
            if (!pending()) return Outcome.Superseded
            val ready = candidate
            val player = ready.enginePlayer.player
            if (player.currentMediaItem != replacement || !admission.consume(attempt, identity)) {
                return Outcome.Failed
            }
            // The transfer owns the lifetime on entry. Retain an idempotent cleanup
            // reference until it returns normally or ordered fatal cleanup is attempted.
            irreversible = true
            when (transfer(ready, ::owns)) {
                PlaybackEngineOwner.Transfer.Rejected -> {
                    irreversible = false
                    candidate = null
                    return if (owns()) Outcome.Failed else Outcome.Superseded
                }
                PlaybackEngineOwner.Transfer.CloseSession -> return close()
                PlaybackEngineOwner.Transfer.Committed -> candidate = null
            }
            // No suspension or use of the retired original after the irreversible boundary.
            if (!refresh(replacement, player)) return close()
            if (snapshot.playWhenReady && canResume(player)) player.play()
            return Outcome.Committed
        } catch (cancelled: CancellationException) {
            if (irreversible) close()
            throw cancelled
        } catch (error: Exception) {
            Timber.e("Engine change failed: %s", error.javaClass.simpleName)
            return if (irreversible) close() else if (current()) Outcome.Failed else Outcome.Superseded
        } finally {
            admission.cancel(attempt)
            try {
                candidate?.release()
            } catch (error: Exception) {
                Timber.e("Unpublished engine cleanup failed: %s", error.javaClass.simpleName)
            }
        }
    }
}
