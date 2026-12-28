package dev.jdtech.jellyfin.player.local.engine

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class EngineChangeStagingTest {
    private val identity = EngineChangeAdmission.Identity("item", "source", 1)
    private val item = MediaItem.Builder().setMediaId("item").setUri("https://example.test/video").build()
    private val off = TrackSelectionParameters.DEFAULT.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()

    private class Fixture(private val item: MediaItem, off: TrackSelectionParameters) : PlayerEngine {
        override val id = PlayerEngineId.MPV
        var created = 0
        var released = 0
        var requests = 0
        var ready = true
        var respond = true
        var accept = true
        var wrongPath = false
        var failPrepare = false
        var playIntent = false
        var position = 1234L
        var parameters = off
        var playback = PlaybackParameters(1.25f)
        var delay = -200
        var loaded: MediaItem? = item
        var onRead: (() -> Unit)? = null
        var pending: ((EngineChangeNativeReadback?) -> Unit)? = null
        val fake = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getApplicationLooper" -> Looper.myLooper()
                "getCurrentMediaItem" -> loaded
                "getMediaItemCount" -> 1
                "getCurrentMediaItemIndex" -> 0
                "getPlaybackState" -> if (ready) Player.STATE_READY else Player.STATE_BUFFERING
                "getPlayerError" -> null
                "getPlayWhenReady" -> playIntent
                "isPlaying" -> false
                "getCurrentPosition" -> position
                "getPlaybackParameters" -> playback
                "getTrackSelectionParameters" -> parameters
                "getCurrentTracks" -> Tracks.EMPTY
                "setPlayWhenReady" -> { playIntent = args!![0] as Boolean; null }
                "setMediaItem" -> { loaded = args!![0] as MediaItem; position = args[1] as Long; null }
                "prepare" -> { if (failPrepare) error("prepare fixture"); null }
                "setTrackSelectionParameters" -> { parameters = args!![0] as TrackSelectionParameters; null }
                "setPlaybackParameters" -> { playback = args!![0] as PlaybackParameters; null }
                "release" -> { released++; null }
                else -> error("Unexpected player method: ${method.name}")
            }
        } as Player
        override fun create(config: PlayerEngineConfig): EnginePlayer {
            created++
            return object : EnginePlayer, EngineChangeReadbackProvider {
                override val player: Player get() = fake
                override fun setSubtitleDelayMs(delayMs: Int) { delay = delayMs }
                override fun requestEngineChangeReadback(expected: MediaItem, result: (EngineChangeNativeReadback?) -> Unit): Boolean {
                    requests++
                    onRead?.invoke()
                    if (!accept) return false
                    if (respond) result(native()) else pending = result
                    return true
                }
            }
        }
        fun native() = EngineChangeNativeReadback(
            if (wrongPath) "https://example.test/other" else item.localConfiguration!!.uri.toString(),
            1, true, true, false, false, position / 1000.0, playback.speed.toDouble(),
            delay / 1000.0, "no", "no",
        )
    }

    private fun admission(): Pair<EngineChangeAdmission, EngineChangeAdmission.Attempt> {
        val admission = EngineChangeAdmission()
        assertTrue(admission.bind(identity))
        return admission to assertNotNull(admission.reserve(identity, EngineChangeAdmission.Eligibility(
            PlayerEngineId.EXOPLAYER, true, true, true, true, true, true, false,
        )))
    }

    private fun snapshot() = assertNotNull(EngineChangePlaybackState.capture(
        Fixture(item, off).fake, identity, -200, true,
    ))

    private suspend fun stage(
        scope: kotlinx.coroutines.CoroutineScope,
        fixture: Fixture,
        admission: EngineChangeAdmission,
        attempt: EngineChangeAdmission.Attempt,
        observed: () -> EngineChangeAdmission.Identity? = { identity },
        complete: Boolean = true,
        expected: MediaItem = item,
    ) = EngineChangeStaging(timeoutMs = 100, pollMs = 10).prepare(
        admission, attempt, snapshot(), expected, fixture,
        PlayerEngineConfig(OkHttpClient(), { 0L }, { 0L }, { 0L }, scope),
        observed, { complete }, 1,
    )

    @Test fun verifiedCandidateRemainsPausedAndTransfersOwnershipWithoutConsumingAttempt() = runTest {
        val (admission, attempt) = admission()
        val fixture = Fixture(item, off)
        val lifetime = assertNotNull(stage(this, fixture, admission, attempt))
        assertEquals(1, fixture.created)
        assertEquals(1, fixture.requests)
        assertFalse(fixture.playIntent)
        assertEquals(0, fixture.released)
        assertTrue(admission.consume(attempt, identity))
        lifetime.release()
        lifetime.release()
        assertEquals(1, fixture.released)
    }

    @Test fun timeoutWhileWaitingForNativeCallbackReleasesAndIgnoresLateResult() = runTest {
        val (admission, attempt) = admission()
        val fixture = Fixture(item, off).apply { respond = false }
        assertNull(stage(this, fixture, admission, attempt))
        assertEquals(1, fixture.requests)
        assertEquals(1, fixture.released)
        assertFalse(admission.consume(attempt, identity))
        fixture.pending?.invoke(fixture.native())
        assertEquals(1, fixture.released)
    }

    @Test fun invalidationDuringReadbackPreventsTransfer() = runTest {
        val (admission, attempt) = admission()
        val fixture = Fixture(item, off).apply { onRead = { admission.invalidate() } }
        assertNull(stage(this, fixture, admission, attempt))
        assertEquals(1, fixture.released)
        assertFalse(admission.consume(attempt, identity))
    }

    @Test fun cancellationWhilePreparingReleasesOnceAndPropagates() = runTest {
        val (admission, attempt) = admission()
        val fixture = Fixture(item, off).apply { ready = false }
        val job = async { stage(this, fixture, admission, attempt) }
        runCurrent()
        assertEquals(1, fixture.created)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, fixture.released)
        assertFalse(admission.consume(attempt, identity))
    }

    @Test fun preparationExceptionReleasesAndDoesNotReplenishAttempt() = runTest {
        val (admission, attempt) = admission()
        val fixture = Fixture(item, off).apply { failPrepare = true }
        assertFailsWith<IllegalStateException> { stage(this, fixture, admission, attempt) }
        assertEquals(1, fixture.released)
        assertFalse(admission.consume(attempt, identity))
    }

    @Test fun nativeMismatchOrUnknownInventoryCannotTransfer() = runTest {
        val (a, x) = admission()
        val wrong = Fixture(item, off).apply { wrongPath = true }
        assertNull(stage(this, wrong, a, x))
        assertEquals(1, wrong.released)
        val (b, y) = admission()
        val incomplete = Fixture(item, off)
        assertNull(stage(this, incomplete, b, y, complete = false))
        assertEquals(0, incomplete.requests)
        assertEquals(1, incomplete.released)
    }

    @Test fun staleIdentityAndDisallowedUriDoNotAllocateCandidate() = runTest {
        val (a, x) = admission()
        val stale = Fixture(item, off)
        assertNull(stage(this, stale, a, x, observed = { identity.copy(generation = 2) }))
        assertEquals(0, stale.created)
        val (b, y) = admission()
        val local = Fixture(item, off)
        assertNull(stage(this, local, b, y, expected = item.buildUpon().setUri("file:///video").build()))
        assertEquals(0, local.created)
    }

    @Test fun duplicatePreparationCannotAllocateOrCancelTheFirstCandidate() = runTest {
        val (admission, attempt) = admission()
        val first = Fixture(item, off).apply { respond = false }
        val second = Fixture(item, off)
        val sessionScope = this
        val job = async { stage(sessionScope, first, admission, attempt) }
        runCurrent()
        assertEquals(1, first.requests)
        assertNull(stage(this, second, admission, attempt))
        assertEquals(0, second.created)
        assertTrue(admission.isPending(attempt, identity))
        first.pending?.invoke(first.native())
        val lifetime = assertNotNull(job.await())
        assertTrue(admission.consume(attempt, identity))
        lifetime.release()
        assertEquals(1, first.released)
    }
}
