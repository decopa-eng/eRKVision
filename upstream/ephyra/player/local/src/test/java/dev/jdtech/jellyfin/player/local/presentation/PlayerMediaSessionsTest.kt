package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.exoplayer.ExoPlayer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class PlayerMediaSessionsTest {
    @Test fun existingMediaSessionRetainsIdentityAndRejectsStaleRebind() {
        val app = RuntimeEnvironment.getApplication()
        val old = ExoPlayer.Builder(app).build()
        val next = ExoPlayer.Builder(app).build()
        val sessions = AndroidPlayerMediaSessions(app)
        val session = sessions.create(old)
        try {
            val id = session.id
            val token = session.token
            assertTrue(sessions.rebindPlayer(session, old, old))
            assertTrue(sessions.rebindPlayer(session, old, next))
            assertSame(next, session.player)
            assertEquals(id, session.id)
            assertEquals(token, session.token)
            assertFalse(sessions.rebindPlayer(session, old, old))
            assertSame(next, session.player)
            assertTrue(sessions.rebindPlayer(session, next, old))
            assertSame(old, session.player)
        } finally {
            session.release()
            next.release()
            old.release()
        }
    }
}
