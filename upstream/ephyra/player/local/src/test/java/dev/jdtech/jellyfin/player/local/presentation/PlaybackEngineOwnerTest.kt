package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.ForwardingPlayer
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
        var oldReleases = 0
        var nextReleases = 0
        var ready = false
        var failAttach = false
        val old = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun release() { oldReleases++; super.release() }
        }
        val next = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun getPlaybackState(): Int = if (ready) Player.STATE_READY else super.getPlaybackState()
            override fun release() { nextReleases++; super.release() }
        }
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
            surface.bind(this, old) {
                attached = it
                if (it === next && failAttach) error("surface fixture")
            }
        }

        fun lifetime(player: Player): EngineLifetime = EngineLifetime.create(
            object : PlayerEngine {
                override val id = PlayerEngineId.EXOPLAYER
                override fun create(config: PlayerEngineConfig) = object : EnginePlayer {
                    override val player: Player = player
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

    @Test fun committedTransferPublishesSamePlayerInAllControlPlanesAndReleasesOld() {
        val f = Fixture()
        try {
            f.ready = true
            val token = f.session.token
            assertEquals(PlaybackEngineOwner.Transfer.Committed,
                f.owner.transferPaused(f.old, f.nextLifetime, f.callbacks, f.surface,
                    f.sessions, f.session) { true })
            assertSame(f.next, f.owner.player)
            assertSame(f.next, f.owner.players.value)
            assertSame(f.next, f.attached)
            assertSame(f.next, f.session.player)
            assertEquals(token, f.session.token)
            assertEquals(1, f.oldReleases)
            assertEquals(0, f.nextReleases)
            assertFalse(f.next.playWhenReady)
        } finally { f.close() }
        assertEquals(1, f.nextReleases)
    }

    @Test fun partialSurfaceFailureRetainsBothLifetimesUntilOrderedSessionCleanup() {
        val f = Fixture()
        try {
            f.ready = true
            f.failAttach = true
            assertEquals(PlaybackEngineOwner.Transfer.CloseSession,
                f.owner.transferPaused(f.old, f.nextLifetime, f.callbacks, f.surface,
                    f.sessions, f.session) { true })
            assertSame(f.old, f.owner.players.value)
            assertSame(f.next, f.attached)
            assertEquals(0, f.oldReleases)
            assertEquals(0, f.nextReleases)
            f.failAttach = false
        } finally { f.close() }
        assertEquals(1, f.oldReleases)
        assertEquals(1, f.nextReleases)
    }

    @Test fun invalidationAfterControlPlaneMovesPreventsPublication() {
        val f = Fixture()
        try {
            f.ready = true
            var checks = 0
            assertEquals(PlaybackEngineOwner.Transfer.CloseSession,
                f.owner.transferPaused(f.old, f.nextLifetime, f.callbacks, f.surface,
                    f.sessions, f.session) { ++checks == 1 })
            assertSame(f.old, f.owner.players.value)
            assertSame(f.next, f.session.player)
            assertEquals(0, f.oldReleases)
            assertEquals(0, f.nextReleases)
        } finally { f.close() }
    }

    @Test fun aliasedCandidateDoesNotReleaseTheOwnedNativePlayer() {
        val f = Fixture()
        try {
            val alias = f.lifetime(f.old)
            assertEquals(PlaybackEngineOwner.Transfer.Rejected,
                f.owner.transferPaused(f.old, alias, f.callbacks, f.surface,
                    f.sessions, f.session) { true })
            alias.release()
            assertEquals(0, f.oldReleases)
            assertSame(f.old, f.session.player)
        } finally { f.close() }
        assertEquals(1, f.oldReleases)
    }
}
