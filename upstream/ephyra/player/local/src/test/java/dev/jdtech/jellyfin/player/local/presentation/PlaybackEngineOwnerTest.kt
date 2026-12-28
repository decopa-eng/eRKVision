package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.local.engine.EngineLifetime
import dev.jdtech.jellyfin.player.local.engine.EnginePlayer
import dev.jdtech.jellyfin.player.local.engine.PlayerEngine
import dev.jdtech.jellyfin.player.local.engine.PlayerEngineConfig
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class PlaybackEngineOwnerTest {
    private class Fixture {
        val parent = Job()
        val app = RuntimeEnvironment.getApplication()
        val old = ExoPlayer.Builder(app).build()
        val next = ExoPlayer.Builder(app).build()
        val sessions = AndroidPlayerMediaSessions(app)
        val session = sessions.create(old)
        val callbacks = PlaybackCallbackOwner(object : Player.Listener {})
        val surface = PlaybackSurfaceOwner<Player>()
        var attached: Player? = null
        val oldLifetime = lifetime(old)
        val nextLifetime = lifetime(next)
        val owner = PlaybackEngineOwner(oldLifetime)

        init {
            callbacks.bind(old)
            surface.bind(this, old) { attached = it }
        }

        private fun lifetime(player: Player): EngineLifetime = EngineLifetime.create(
            object : PlayerEngine {
                override val id = PlayerEngineId.EXOPLAYER
                override fun create(config: PlayerEngineConfig) = object : EnginePlayer {
                    override val player = player
                    override fun setSubtitleDelayMs(delayMs: Int) = Unit
                }
            },
            PlayerEngineConfig(OkHttpClient(), { 0L }, { 0L }, { 0L },
                CoroutineScope(parent + Dispatchers.Unconfined)),
        )

        fun close() {
            surface.close()
            callbacks.close()
            session.release()
            owner.close()
            nextLifetime.release()
            parent.cancel()
        }
    }

    @Test fun initialPlayerAndPublishedPlayerAgreeAndCloseIsIdempotent() {
        val f = Fixture()
        try {
            assertSame(f.old, f.owner.player)
            assertSame(f.old, f.owner.players.value)
            assertSame(f.old, f.owner.enginePlayer.player)
            assertSame(f.old, f.attached)
            assertSame(f.old, f.session.player)
        } finally { f.close() }
        f.owner.close()
        assertFalse(f.parent.isActive)
    }

    @Test fun rejectsUnreadyCandidateBeforeChangingAnyControlPlane() {
        val f = Fixture()
        try {
            assertEquals(PlaybackEngineOwner.Transfer.Rejected,
                f.owner.transferPaused(f.old, f.nextLifetime, f.callbacks, f.surface,
                    f.sessions, f.session) { true })
            assertSame(f.old, f.owner.player)
            assertSame(f.old, f.owner.players.value)
            assertSame(f.old, f.attached)
            assertSame(f.old, f.session.player)
            assertTrue(f.parent.isActive)
        } finally { f.close() }
    }

    @Test fun alreadyOwnedLifetimeCannotBeReleasedByRejectedTransfer() {
        val f = Fixture()
        try {
            assertEquals(PlaybackEngineOwner.Transfer.Rejected,
                f.owner.transferPaused(f.old, f.oldLifetime, f.callbacks, f.surface,
                    f.sessions, f.session) { true })
            assertSame(f.old, f.owner.player)
            assertTrue(f.old.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            assertSame(f.old, f.session.player)
        } finally { f.close() }
    }
}
