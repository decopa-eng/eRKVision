package dev.jdtech.jellyfin.player.local.presentation

import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import dev.jdtech.jellyfin.player.local.engine.EngineLifetime
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Owns the initial and any later engine of one session, on the application thread.
 * A transfer never starts playback. A partially applied control-plane transfer cannot
 * safely be rolled back: retain both lifetimes until the caller closes surface, listener
 * and media session in that order, then [close]. No live caller may ignore CloseSession.
 */
internal class PlaybackEngineOwner(initial: EngineLifetime) {
    private var current = initial
    private var pending: EngineLifetime? = null
    private var closed = false
    private var poisoned = false
    private val published = MutableStateFlow(initial.enginePlayer.player)
    val players: StateFlow<Player> = published.asStateFlow()
    val player: Player get() = current.enginePlayer.player
    val enginePlayer: EnginePlayer get() = current.enginePlayer
    val engineId get() = current.engineId

    enum class Transfer { Rejected, Committed, CloseSession }

    /**
     * Caller exclusively owns a verified paused candidate and has consumed admission.
     * This consumes its lifetime, including on rejection (except the already owned lifetime).
     * No suspending operations, user callbacks or playback resume after final validation.
     */
    fun transferPaused(
        expected: Player,
        candidate: EngineLifetime,
        callbacks: PlaybackCallbackOwner,
        surface: PlaybackSurfaceOwner<Player>,
        sessions: PlayerMediaSessions,
        session: MediaSession,
        stillCurrent: () -> Boolean,
    ): Transfer {
        if (candidate === current || candidate === pending) return Transfer.Rejected
        val replacement = candidate.enginePlayer.player
        if (replacement === player) {
            // An invalid alias must not release the active native player.
            candidate.abandonSharedPlayer()
            return Transfer.Rejected
        }
        if (closed || poisoned || pending != null || player !== expected) {
            release(candidate)
            return Transfer.Rejected
        }
        try {
            val looper = expected.applicationLooper
            if (Looper.myLooper() !== looper || replacement.applicationLooper !== looper ||
                session.player !== expected || expected.playWhenReady || expected.isPlaying ||
                replacement.playWhenReady || replacement.isPlaying ||
                replacement.playbackState != Player.STATE_READY || replacement.playerError != null ||
                !replacement.canAdvertiseSession() || !stillCurrent()
            ) {
                release(candidate)
                return Transfer.Rejected
            }
        } catch (_: Exception) {
            release(candidate)
            return Transfer.Rejected
        }
        // The final preflight callback may synchronously invalidate/close the session.
        if (closed || poisoned || pending != null || player !== expected) {
            release(candidate)
            return Transfer.Rejected
        }
        pending = candidate
        val old = current
        fun ownsTransfer() = !closed && !poisoned && pending === candidate && current === old
        try {
            // The replacement may emit callbacks during view or controller rebinding.
            // Both registrations must be fenced until the active getter changes.
            if (!callbacks.prepareReplacement(expected, replacement) || !ownsTransfer() ||
                !surface.rebindPlayer(expected, replacement) || !ownsTransfer() ||
                !sessions.rebindPlayer(session, expected, replacement) || !ownsTransfer() ||
                !stillCurrent() || !ownsTransfer() || !callbacks.activatePrepared(replacement)
            ) {
                poisoned = true
                return Transfer.CloseSession
            }
            current = candidate
            pending = null
            // Publish only when all synchronous bindings and the current getter agree.
            published.value = replacement
            release(old)
            return Transfer.Committed
        } catch (_: Exception) {
            poisoned = true
            return Transfer.CloseSession
        }
    }

    /** Called only after all session control-plane cleanup has been attempted. */
    fun close() {
        if (closed) return
        closed = true
        val extra = pending
        pending = null
        release(current)
        if (extra != null && extra !== current) release(extra)
    }

    private fun release(lifetime: EngineLifetime) {
        try {
            lifetime.release()
        } catch (error: Exception) {
            Timber.e("Playback engine cleanup failed: %s", error.javaClass.simpleName)
        }
    }
}
