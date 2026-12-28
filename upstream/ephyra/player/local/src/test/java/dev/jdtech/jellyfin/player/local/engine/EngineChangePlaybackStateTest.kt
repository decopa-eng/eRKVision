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
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import dev.jdtech.jellyfin.player.local.engine.mpv.MPVPlayer
import dev.jdtech.jellyfin.player.local.engine.mpv.MpvSubtitleFiles
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    private val identity = EngineChangeAdmission.Identity("item".toItemId(), "version".toMediaSourceId(), 7)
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
        mediaItem: MediaItem = MediaItem.Builder().setMediaId(mediaId).build(),
        state: Int = Player.STATE_READY,
        count: Int = 1,
        index: Int = 0,
        playing: Boolean = false,
    ): Player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
        when (method.name) {
            "getCurrentMediaItem" -> mediaItem
            "getMediaItemCount" -> count
            "getCurrentMediaItemIndex" -> index
            "getPlaybackState" -> state
            "getPlayerError" -> null
            "isPlaying" -> playing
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

    private val expectedItem = MediaItem.Builder().setMediaId("item")
        .setUri("https://example.test/stream").build()

    private fun native(
        path: String = "https://example.test/stream",
        position: Double = 12.345,
        speed: Double = 1.25,
        delay: Double = -0.350,
        audioId: String = "11",
        textId: String = "12",
        paused: Boolean = true,
        seeking: Boolean = false,
        seekable: Boolean = true,
        ended: Boolean = false,
        count: Int = 1,
    ) = EngineChangeNativeReadback(path, count, paused, seekable, seeking, ended,
        position, speed, delay, audioId, textId)

    private class Prepared(val snapshot: EngineChangePlaybackState, val tracks: Tracks,
        val parameters: TrackSelectionParameters)

    private fun prepared(): Prepared {
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks(listOf(group(audio, true), group(text, true)))), identity, -350, true))
        val target = Tracks(listOf(group(audio.buildUpon().setId("11").build(), true),
            group(text.buildUpon().setId("12").build(), true)))
        val parameters = assertNotNull(snapshot.replacementTrackParameters(identity, target, defaults, true))
        return Prepared(snapshot, target, parameters)
    }

    @Test fun acceptsOnlyMatchingPreparedNativeAndMedia3State() {
        val p = prepared()
        val candidate = player(p.tracks, p.parameters, mediaItem = expectedItem)
        assertTrue(p.snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, native(), true, 1))
        assertFalse(p.snapshot.verifiesPreparedReplacement(identity.copy(generation = 8),
            expectedItem, candidate, native(), true, 1))
        assertFalse(p.snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, native(), false, 1))
        assertFalse(p.snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, native(), true, 1001))
    }

    @Test fun rejectsNativeWrongPathPositionSpeedDelayAndTrackSelection() {
        val p = prepared()
        val candidate = player(p.tracks, p.parameters, mediaItem = expectedItem)
        for (readback in listOf(native(path = "https://example.test/other"), native(position = 13.0),
            native(position = Double.NaN), native(speed = 1.0), native(delay = 0.0),
            native(audioId = "auto"), native(audioId = "99"), native(textId = "no"),
            native(paused = false), native(seeking = true), native(seekable = false),
            native(ended = true), native(count = 2))) {
            assertFalse(p.snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, readback, true, 10))
        }
    }

    @Test fun rejectsCachedParametersWithoutActualSelectedTrackAndUnreadyCandidate() {
        val p = prepared()
        val noSelection = Tracks(listOf(group(audio.buildUpon().setId("11").build()),
            group(text.buildUpon().setId("12").build())))
        for (candidate in listOf(
            player(noSelection, p.parameters, mediaItem = expectedItem),
            player(p.tracks, defaults, mediaItem = expectedItem),
            player(p.tracks, p.parameters, mediaItem = expectedItem, state = Player.STATE_BUFFERING),
            player(p.tracks, p.parameters, mediaItem = expectedItem, play = true),
            player(p.tracks, p.parameters, mediaItem = expectedItem, playing = true),
            player(p.tracks, p.parameters, mediaItem = expectedItem, count = 2),
            player(p.tracks, p.parameters, mediaItem = expectedItem, index = 1),
            player(p.tracks, p.parameters, mediaItem = expectedItem, position = 0L),
            player(p.tracks, p.parameters, mediaItem = expectedItem.buildUpon().setUri("https://example.test/other").build()),
        )) {
            assertFalse(p.snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, native(), true, 10))
        }
    }

    @Test fun disabledTracksRequireNativeOffRatherThanUnconfirmedAuto() {
        val off = defaults.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks.EMPTY, off), identity, -350, true))
        val candidate = player(Tracks.EMPTY, off, mediaItem = expectedItem)
        assertTrue(snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate,
            native(audioId = "no", textId = "no"), true, 1))
        assertFalse(snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate,
            native(audioId = "auto", textId = "no"), true, 1))
    }

    private fun parsedMpvTracks(extraAudio: String = ""): Tracks =
        MPVPlayer.getTracks(
            """[{"id":11,"type":"audio","selected":true,"codec":"aac","title":"Original","lang":"eng","demux-channel-count":2,"demux-samplerate":48000},
                {"id":12,"type":"sub","selected":true,"codec":"subrip","title":"Turkish","lang":"tur"}$extraAudio]""",
            MpvSubtitleFiles(),
        )

    @Test fun realMpvTrackParserMatchesKnownExoAacAndSubripAliases() {
        val source = Tracks(listOf(group(audio.buildUpon().setCodecs("mp4a.40.2").build(), true), group(text, true)))
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(player(source), identity, -350, true))
        val target = parsedMpvTracks()
        val mapped = assertNotNull(snapshot.replacementTrackParameters(identity, target, defaults, true))
        assertEquals(setOf("11", "12"), mapped.overrides.keys.map { it.getFormat(0).id }.toSet())
        val candidate = player(target, mapped, mediaItem = expectedItem)
        assertTrue(snapshot.verifiesPreparedReplacement(identity, expectedItem, candidate, native(), true, 1))
    }

    @Test fun aliasesDoNotCollapseDuplicateTracksOrConflictingCodecMetadata() {
        val snapshot = assertNotNull(EngineChangePlaybackState.capture(
            player(Tracks(listOf(group(audio, true), group(text, true)))), identity, -350, true))
        val duplicate = parsedMpvTracks(""",{"id":13,"type":"audio","selected":false,"codec":"aac","title":"Original","lang":"eng","demux-channel-count":2,"demux-samplerate":48000}""")
        assertNull(snapshot.replacementTrackParameters(identity, duplicate, defaults, true))
        val wrong = Tracks(listOf(group(audio.buildUpon().setId("11").setCodecs("mp4a.40.5").build(), true),
            group(text.buildUpon().setId("12").build(), true)))
        assertNull(snapshot.replacementTrackParameters(identity, wrong, defaults, true))
        val unknown = Tracks(listOf(group(audio.buildUpon().setId("11").setSampleRate(Format.NO_VALUE).build(), true),
            group(text.buildUpon().setId("12").build(), true)))
        assertNull(snapshot.replacementTrackParameters(identity, unknown, defaults, true))
    }
}
