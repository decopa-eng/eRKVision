package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class PlaybackCallbackOwnerTest {
    private class FakePlayer {
        lateinit var listener: Player.Listener
        var adds = 0
        var removes = 0
        var failAdd = false
        var failRemove = false
        val player = Proxy.newProxyInstance(Player::class.java.classLoader,
            arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    adds++
                    listener = args!![0] as Player.Listener
                    if (failAdd) error("partial registration")
                    null
                }
                "removeListener" -> {
                    assertSame(listener, args!![0])
                    removes++
                    // Simulate a final synchronous event from the retiring engine.
                    listener.onPlaybackStateChanged(Player.STATE_ENDED)
                    if (failRemove) error("detach failed")
                    null
                }
                else -> error("Unexpected player access: ${method.name}")
            }
        } as Player
    }

    private class Fixture {
        val events = mutableListOf<String>()
        val owner = PlaybackCallbackOwner(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { events += "state:$state" }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { events += "item" }
            override fun onTracksChanged(tracks: Tracks) { events += "tracks" }
            override fun onIsPlayingChanged(isPlaying: Boolean) { events += "playing:$isPlaying" }
        })
    }

    @Test fun replacementFencesRetiredCallbacksAndDeliversNewCallbacks() {
        val f = Fixture()
        val old = FakePlayer()
        val next = FakePlayer()
        assertTrue(f.owner.bind(old.player))
        old.listener.onPlaybackStateChanged(Player.STATE_READY)
        assertTrue(f.owner.bind(next.player))
        old.listener.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        old.listener.onTracksChanged(Tracks.EMPTY)
        old.listener.onIsPlayingChanged(false)
        next.listener.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        next.listener.onTracksChanged(Tracks.EMPTY)
        next.listener.onIsPlayingChanged(true)
        assertEquals(listOf("state:${Player.STATE_READY}", "item", "tracks", "playing:true"), f.events)
        assertEquals(1, old.removes)
        f.owner.close()
    }

    @Test fun repeatBindIsIdempotentAndClosePermanentlyFencesEvents() {
        val f = Fixture()
        val old = FakePlayer()
        assertTrue(f.owner.bind(old.player))
        assertTrue(f.owner.bind(old.player))
        assertEquals(1, old.adds)
        f.owner.close()
        f.owner.close()
        old.listener.onIsPlayingChanged(true)
        assertFalse(f.owner.bind(FakePlayer().player))
        assertEquals(1, old.removes)
        assertTrue(f.events.isEmpty())
    }

    @Test fun failedDetachRetainsInactiveBindingAndPreventsReplacement() {
        val f = Fixture()
        val old = FakePlayer()
        val next = FakePlayer()
        f.owner.bind(old.player)
        old.failRemove = true
        assertFailsWith<IllegalStateException> { f.owner.bind(next.player) }
        old.listener.onIsPlayingChanged(true)
        assertEquals(0, next.adds)
        assertTrue(f.events.isEmpty())
        old.failRemove = false
        assertTrue(f.owner.bind(next.player))
        assertEquals(2, old.removes)
        next.listener.onIsPlayingChanged(true)
        assertEquals(listOf("playing:true"), f.events)
        f.owner.close()
    }

    @Test fun partialRegistrationFailureIsFencedAndCanBeCleanedUp() {
        val f = Fixture()
        val old = FakePlayer()
        val next = FakePlayer()
        old.failAdd = true
        assertFailsWith<IllegalStateException> { f.owner.bind(old.player) }
        old.listener.onIsPlayingChanged(true)
        assertTrue(f.events.isEmpty())
        assertTrue(f.owner.bind(next.player))
        assertEquals(1, old.removes)
        next.listener.onIsPlayingChanged(true)
        assertEquals(listOf("playing:true"), f.events)
        f.owner.close()
    }

    @Test fun preparedReplacementFencesBothUntilExplicitActivation() {
        val f = Fixture()
        val old = FakePlayer()
        val next = FakePlayer()
        assertTrue(f.owner.bind(old.player))
        assertTrue(f.owner.prepareReplacement(old.player, next.player))
        old.listener.onIsPlayingChanged(true)
        next.listener.onIsPlayingChanged(true)
        assertTrue(f.events.isEmpty())
        assertFalse(f.owner.activatePrepared(old.player))
        assertTrue(f.owner.activatePrepared(next.player))
        next.listener.onIsPlayingChanged(true)
        assertEquals(listOf("playing:true"), f.events)
        f.owner.close()
    }
}
