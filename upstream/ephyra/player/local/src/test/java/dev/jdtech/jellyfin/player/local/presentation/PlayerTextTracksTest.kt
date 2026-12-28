package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import dev.jdtech.jellyfin.player.local.mapping.selectTrackAtIndex
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class PlayerTextTracksTest {
    private class Fixture(id: String, label: String, selected: Boolean) {
        val group = TrackGroup(id, Format.Builder().setId(id).setLabel(label)
            .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        private val tracks = Tracks(listOf(Tracks.Group(group, false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected))))
        var parameters = TrackSelectionParameters.DEFAULT.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        var writes = 0
        val player = Proxy.newProxyInstance(Player::class.java.classLoader,
            arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getCurrentTracks" -> tracks
                "getTrackSelectionParameters" -> parameters
                "setTrackSelectionParameters" -> {
                    writes++
                    parameters = args!![0] as TrackSelectionParameters
                    null
                }
                else -> error("Unexpected player access: ${method.name}")
            }
        } as Player
    }

    @Test fun readsAndSelectsOnlyCurrentEngineTracks() {
        val old = Fixture("old", "Old", true)
        val next = Fixture("next", "Turkish", false)
        var current = old.player
        val tracks = PlayerTextTracks { current }
        assertEquals(listOf("Old"), tracks.labels())
        assertTrue(tracks.isSelected(0))
        current = next.player
        assertEquals(listOf("Turkish"), tracks.labels())
        assertFalse(tracks.isSelected(0))
        tracks.select(0)
        assertEquals(0, old.writes)
        assertEquals(1, next.writes)
        assertTrue(old.parameters.overrides.isEmpty())
        assertEquals(setOf(next.group), next.parameters.overrides.keys)
        assertEquals(listOf(0), next.parameters.overrides.getValue(next.group).trackIndices)
        assertFalse(C.TRACK_TYPE_TEXT in next.parameters.disabledTrackTypes)
    }

    @Test fun selectionResolvesOnePlayerAndInvalidIndexDoesNotWrite() {
        val old = Fixture("old", "Old", false)
        val next = Fixture("next", "Next", false)
        var reads = 0
        val tracks = PlayerTextTracks { if (reads++ == 0) old.player else next.player }
        tracks.select(0)
        assertEquals(1, reads)
        assertEquals(setOf(old.group), old.parameters.overrides.keys)
        assertEquals(0, next.writes)
        tracks.select(4)
        assertEquals(2, reads)
        assertEquals(0, next.writes)
    }

    @Test fun noneClearsOnlyRequestedTypeAndInvalidIndexDoesNotWrite() {
        val fixture = Fixture("text", "Turkish", false)
        val audio = TrackGroup("audio", Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build())
        fixture.parameters = fixture.parameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(audio, 0)).build()
        assertTrue(fixture.player.selectTrackAtIndex(C.TRACK_TYPE_TEXT, 0))
        assertEquals(setOf(audio, fixture.group), fixture.parameters.overrides.keys)
        assertFalse(fixture.player.selectTrackAtIndex(C.TRACK_TYPE_TEXT, 5))
        assertFalse(fixture.player.selectTrackAtIndex(C.TRACK_TYPE_TEXT, -2))
        assertEquals(1, fixture.writes)
        assertTrue(fixture.player.selectTrackAtIndex(C.TRACK_TYPE_TEXT, -1))
        assertEquals(setOf(audio), fixture.parameters.overrides.keys)
        assertTrue(C.TRACK_TYPE_TEXT in fixture.parameters.disabledTrackTypes)
        assertFalse(C.TRACK_TYPE_AUDIO in fixture.parameters.disabledTrackTypes)
        assertEquals(2, fixture.writes)
    }

    @Test fun deviceSubtitleSelectionDoesNotTreatNegativeIndexAsNone() {
        val fixture = Fixture("text", "Turkish", false)
        val tracks = PlayerTextTracks { fixture.player }
        tracks.select(0)
        tracks.select(-1)
        assertEquals(1, fixture.writes)
        assertEquals(setOf(fixture.group), fixture.parameters.overrides.keys)
        assertFalse(C.TRACK_TYPE_TEXT in fixture.parameters.disabledTrackTypes)
    }
}
