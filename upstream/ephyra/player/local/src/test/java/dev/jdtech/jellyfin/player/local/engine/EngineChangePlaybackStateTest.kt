package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class EngineChangePlaybackStateTest {
    private val identity = EngineChangeAdmission.Identity("item", "version", 7)
    private val defaults = TrackSelectionParameters.DEFAULT
    private val audio = Format.Builder().setId("old-a").setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setLabel("Original").setLanguage("eng").setChannelCount(2).setSampleRate(48000).build()
    private val text = Format.Builder().setId("old-s").setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setLabel("Turkish").setLanguage("tur").build()

    // Media3 group IDs and MPV format IDs are distinct. Keep groups independently
    // identified even when deliberately testing duplicate backend format IDs.
    private var nextGroupId = 0

    private fun group(format: Format, selected: Boolean = false, supported: Boolean = true) =
        Tracks.Group(TrackGroup("fixture-group-${nextGroupId++}", format), false,
            intArrayOf(if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE),
            booleanArrayOf(selected))

    private fun player(
        tracks: Tracks,
        parameters: TrackSelectionParameters = defaults,
        position: Long = 12345L,
        playback: PlaybackParameters = PlaybackParameters(1.25f),
        mediaId: String = "item",
        play: Boolean = false,
    ): Player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
        when (method.name) {
            "getCurrentMediaItem" -> MediaItem.Builder().setMediaId(mediaId).build()
            "getCurrentPosition" -> position
            "getPlaybackParameters" -> playback
            "getTrackSelectionParameters" -> parameters
            "getCurrentTracks" -> tracks
            "getPlayWhenReady" -> play
            else -> error("Unexpected player access: ${method.name}")
        }
    } as Player

    @Test fun capturesPositionPauseSpeedAndDelayAndRemapsNewGroupIds() {
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks(listOf(group(audio, true), group(text, true)))), identity, -350, true))
        assertEquals(identity, snapshot.identity)
        assertEquals(12345L, snapshot.positionMs)
        assertEquals(false, snapshot.playWhenReady)
        assertEquals(1.25f, snapshot.speed)
        assertEquals(-350, snapshot.subtitleDelayMs)
        val nextAudio = group(audio.buildUpon().setId("new-a").build())
        val nextText = group(text.buildUpon().setId("new-s").build())
        val next = assertNotNull(snapshot.replacementTrackParameters(identity,
            Tracks(listOf(nextText, nextAudio)), defaults, true))
        assertEquals(setOf(nextAudio.mediaTrackGroup, nextText.mediaTrackGroup), next.overrides.keys)
        assertTrue(next.overrides.values.all { it.trackIndices == listOf(0) })
    }

    @Test fun preservesOffAndPlayIntentWithoutCopyingOldOverrides() {
        val off = defaults.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks(listOf(group(audio), group(text))), off, play = true), identity, 0, true))
        assertTrue(snapshot.playWhenReady)
        val target = group(audio.buildUpon().setId("target").build())
        val previous = defaults.buildUpon().setOverrideForType(TrackSelectionOverride(target.mediaTrackGroup, 0)).build()
        val result = assertNotNull(snapshot.replacementTrackParameters(identity, Tracks(listOf(target)), previous, true))
        assertTrue(C.TRACK_TYPE_AUDIO in result.disabledTrackTypes)
        assertTrue(C.TRACK_TYPE_TEXT in result.disabledTrackTypes)
        assertTrue(result.overrides.isEmpty())
    }

    @Test fun refusesUnknownInventoryWrongGenerationAndInvalidPlaybackState() {
        val tracks = Tracks(listOf(group(audio, true)))
        assertNull(EngineChangePlaybackState.capture(player(tracks), identity, 0, false))
        assertNull(EngineChangePlaybackState.capture(player(tracks, mediaId = "other"), identity, 0, true))
        assertNull(EngineChangePlaybackState.capture(player(tracks, position = C.TIME_UNSET), identity, 0, true))
        assertNull(EngineChangePlaybackState.capture(player(tracks, playback = PlaybackParameters(1f, 1.1f)), identity, 0, true))
        assertNull(EngineChangePlaybackState.capture(player(tracks), identity, 180001, true))
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(player(tracks), identity, 0, true))
        assertNull(snapshot.replacementTrackParameters(identity.copy(generation = 8), tracks, defaults, true))
        assertNull(snapshot.replacementTrackParameters(identity, tracks, defaults, false))
    }

    @Test fun refusesAmbiguousOrUnidentifiedSourceSelection() {
        for (tracks in listOf(
            Tracks(listOf(group(audio, true), group(audio.buildUpon().setId("duplicate").build()))),
            Tracks(listOf(group(audio, true), group(audio.buildUpon().setLabel("Other").setLabels(emptyList()).build(), true))),
            Tracks(listOf(group(audio, true, false))),
        )) {
            assertNull(EngineChangePlaybackState.capture(player(tracks), identity, 0, true))
        }
    }

    @Test fun refusesMissingDuplicateOrUnsupportedReplacementWithoutMutatingParameters() {
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks(listOf(group(audio, true)))), identity, 0, true))
        for (tracks in listOf(Tracks.EMPTY, Tracks(listOf(group(audio, supported = false))),
            Tracks(listOf(group(audio), group(audio.buildUpon().setId("duplicate").build()))),
            Tracks(listOf(group(audio.buildUpon().setChannelCount(6).build()))),
            Tracks(listOf(group(audio.buildUpon().setId(null).build()))),
            Tracks(listOf(group(audio), group(audio.buildUpon().setLabel("Different").setLabels(emptyList()).build()))),
            Tracks(listOf(Tracks.Group(TrackGroup("adaptive-fixture", audio, audio.buildUpon().setId("other").setLabel("Other").setLabels(emptyList()).build()),
                false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(false, false)))))) {
            assertNull(snapshot.replacementTrackParameters(identity, tracks, defaults, true))
        }
        assertTrue(defaults.overrides.isEmpty())
    }

    @Test fun refusesPendingOrContradictoryTrackIntent() {
        val track = group(audio)
        assertNull(EngineChangePlaybackState.capture(player(Tracks(listOf(track))), identity, 0, true))
        val override = defaults.buildUpon().setOverrideForType(TrackSelectionOverride(track.mediaTrackGroup, 0)).build()
        assertNull(EngineChangePlaybackState.capture(player(Tracks(listOf(track)), override), identity, 0, true))
        val disabled = defaults.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        assertNull(EngineChangePlaybackState.capture(player(Tracks(listOf(group(audio, true))), disabled), identity, 0, true))
    }
}
