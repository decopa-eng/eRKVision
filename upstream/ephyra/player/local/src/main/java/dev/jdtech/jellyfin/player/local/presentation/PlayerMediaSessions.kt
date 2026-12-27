package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import dev.jdtech.jellyfin.player.local.PlaybackService
import javax.inject.Inject
import kotlin.uuid.Uuid
import timber.log.Timber

/**
 * #969: the media session of a player and [PlaybackService], which keeps the process alive in the
 * background. They need a `Context`, which the player's view model does not take.
 */
interface PlayerMediaSessions {
    /**
     * A new session for [player]. A new player can open while the old one is still alive (a Watch
     * Next link while playing, #187), so each session has its own ID: Media3 allows only one
     * session per ID.
     */
    fun create(player: Player): MediaSession

    /**
     * Rebind the existing controller/session identity on the application thread.
     * Refuse stale ownership or a player that cannot advertise this session.
     * The caller must already own the handoff and quiesce old playback.
     */
    fun rebindPlayer(session: MediaSession, expected: Player, replacement: Player): Boolean =
        rebindSessionPlayer(session, expected, replacement)

    /**
     * Hands [session] to [PlaybackService] and starts it, with a media notification. Tapping the
     * notification or the lock screen controls brings the player back.
     */
    fun startBackground(session: MediaSession)

    /**
     * Stops [PlaybackService] when it still plays [released]. A newer player may already have
     * handed the service its own session: that one is left alone.
     */
    fun stopBackground(released: MediaSession?)
}

/** [PlayerMediaSessions] over the application. */
class AndroidPlayerMediaSessions @Inject constructor(private val application: Application) :
    PlayerMediaSessions {
    override fun create(player: Player): MediaSession =
        MediaSession.Builder(application, player).setId(Uuid.random().toString()).build()

    override fun startBackground(session: MediaSession) {
        session.setSessionActivity(
            PendingIntent.getActivity(
                application,
                0,
                Intent()
                    .setClassName(application.packageName, "dev.jdtech.jellyfin.PlayerActivity"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        val previous = PlaybackService.mediaSession
        PlaybackService.mediaSession = session
        try {
            application.startService(Intent(application, PlaybackService::class.java))
        } catch (error: Exception) {
            if (PlaybackService.mediaSession === session) PlaybackService.mediaSession = previous
            throw error
        }
    }

    override fun stopBackground(released: MediaSession?) {
        if (released == null || PlaybackService.mediaSession !== released) return
        PlaybackService.mediaSession = null
        try {
            application.stopService(Intent(application, PlaybackService::class.java))
        } catch (e: Exception) {
            Timber.e(e)
        }
    }
}

/**
 * Remove control-plane ownership before destroying the engine. A failed cleanup step must
 * not prevent the other owners from releasing their resources or subsequent stop reporting.
 * All operations are synchronous and must run on the owning player's application thread.
 */
internal fun releasePlayerOwnership(
    detachSurface: () -> Unit,
    detachListener: () -> Unit,
    stopBackground: () -> Unit,
    releaseSession: () -> Unit,
    releaseEngine: () -> Unit,
    onFailure: (Exception) -> Unit,
) {
    for (step in listOf(detachSurface, detachListener, stopBackground, releaseSession, releaseEngine)) {
        try {
            step()
        } catch (error: Exception) {
            onFailure(error)
        }
    }
}

/** Media3 requires both players and the caller to use the same application looper. */
internal fun rebindSessionPlayer(session: MediaSession, expected: Player, replacement: Player): Boolean {
    val looper = expected.applicationLooper
    if (Looper.myLooper() !== looper || replacement.applicationLooper !== looper ||
        !replacement.canAdvertiseSession() || session.player !== expected
    ) return false
    if (replacement !== expected) session.setPlayer(replacement)
    return session.player === replacement
}
