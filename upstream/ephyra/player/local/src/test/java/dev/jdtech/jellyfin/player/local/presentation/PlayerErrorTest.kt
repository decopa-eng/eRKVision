package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * #374: a [PlayerEvents.PlayerError] says whether anything was loaded, so the phone player can
 * close when nothing will ever play instead of staying open, empty and silent.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class PlayerErrorTest {

    @Test
    fun `a failed start has nothing loaded and keeps the failure's message`() {
        val failure = IllegalStateException("Invalid HTTP status in response: 404")

        val event = PlayerEvents.PlayerError.startFailed(failure)

        assertTrue(event.nothingLoaded)
        assertEquals("Invalid HTTP status in response: 404", event.error.message)
        assertSame(failure, event.error.cause)
    }

    @Test
    fun `a failed start without a message still has nothing loaded`() {
        // PlaylistManager.toPlayerItem throws a NoSuchElementException without a message for an
        // unfinished download while offline (#454).
        val event = PlayerEvents.PlayerError.startFailed(NoSuchElementException())

        assertTrue(event.nothingLoaded)
        assertNull(event.error.message)
    }

    @Test
    fun `a start that returned no item has nothing loaded`() {
        assertTrue(PlayerEvents.PlayerError.startFailed(null).nothingLoaded)
    }

    @Test
    fun `a playback error on a loaded item keeps the player`() {
        val error = playbackError()

        val event = PlayerEvents.PlayerError.fromPlayer(error, MediaItem.fromUri("https://x/1"))

        assertFalse(event.nothingLoaded)
        assertSame(error, event.error)
    }

    @Test
    fun `a playback error without an item has nothing loaded`() {
        assertTrue(PlayerEvents.PlayerError.fromPlayer(playbackError(), null).nothingLoaded)
    }

    @Test
    fun `initial media construction failure reports once without admitting an empty item`() {
        val failure = IllegalArgumentException("synthetic media construction failure")
        val events = mutableListOf<PlayerEvents.PlayerError>()
        val item = stageInitialMediaItem(
            build = { throw failure },
            onFailure = { events += PlayerEvents.PlayerError.startFailed(it) },
        )

        assertNull(item)
        val event = events.single()
        assertTrue(event.nothingLoaded)
        assertSame(failure, event.error.cause)
    }

    @Test
    fun `successful initial construction returns the exact prepared item without an error`() {
        val prepared = MediaItem.fromUri("file:///synthetic/movie.mp4")
        var failures = 0
        val item = stageInitialMediaItem(
            build = { prepared },
            onFailure = { failures++ },
        )
        assertSame(prepared, item)
        assertEquals(0, failures)
    }

    @Test
    fun `cancelled initial construction propagates without publishing a startup error`() {
        val failure = CancellationException("superseded startup")
        var failures = 0
        val observed = assertFailsWith<CancellationException> {
            stageInitialMediaItem(
                build = { throw failure },
                onFailure = { failures++ },
            )
        }
        assertSame(failure, observed)
        assertEquals(0, failures)
    }

    private fun playbackError() =
        PlaybackException(
            "Source error",
            null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )
}
