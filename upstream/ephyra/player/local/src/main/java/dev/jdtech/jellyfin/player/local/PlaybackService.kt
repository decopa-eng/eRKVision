package dev.jdtech.jellyfin.player.local

import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class PlaybackService : MediaSessionService() {

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        reconcileBackgroundSessions(sessions, mediaSession, ::removeSession, ::addSession)
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        // The static pointer may already name a newer session that was never registered
        // with this instance. Only remove sessions this service actually owns.
        try {
            reconcileBackgroundSessions(sessions, null, ::removeSession, ::addSession)
        } finally {
            super.onDestroy()
        }
    }

    companion object {
        var mediaSession: MediaSession? = null
    }
}

/** Main-thread reconciliation of the service's registered sessions, by reference identity. */
internal fun <T : Any> reconcileBackgroundSessions(
    registered: List<T>,
    desired: T?,
    remove: (T) -> Unit,
    add: (T) -> Unit,
) {
    for (session in registered) {
        if (session !== desired) remove(session)
    }
    if (desired != null && registered.none { it === desired }) add(desired)
}
