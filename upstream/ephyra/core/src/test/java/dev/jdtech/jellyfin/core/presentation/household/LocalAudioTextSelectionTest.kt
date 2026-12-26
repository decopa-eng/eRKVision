package dev.jdtech.jellyfin.core.presentation.household

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(UnstableApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class LocalAudioTextSelectionTest {
    private fun group(id: String, mime: String, support: Int = C.FORMAT_HANDLED): Tracks.Group {
        val format = Format.Builder().setId(id).setSampleMimeType(mime).build()
        return Tracks.Group(TrackGroup(id, format), false, intArrayOf(support), booleanArrayOf(false))
    }

    @Test fun explicitAudioSelectionPreservesTextAndVideoPolicy() {
        val audio = group("audio", "audio/mp4a-latm")
        val text = group("subtitle", "application/x-subrip")
        val video = group("video", "video/avc")
        val original = TrackSelectionParameters.DEFAULT.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setOverrideForType(TrackSelectionOverride(text.mediaTrackGroup, 0))
            .setOverrideForType(TrackSelectionOverride(video.mediaTrackGroup, 0))
            .setPreferredTextLanguage("tr").build()
        val result = requireNotNull(localAudioTextSelection(original, Tracks(listOf(audio,text,video)),
            C.TRACK_TYPE_AUDIO, audio.mediaTrackGroup))
        assertFalse(C.TRACK_TYPE_AUDIO in result.disabledTrackTypes)
        assertEquals(listOf(0), result.overrides.getValue(audio.mediaTrackGroup).trackIndices)
        assertEquals(original.overrides.getValue(text.mediaTrackGroup), result.overrides.getValue(text.mediaTrackGroup))
        assertEquals(original.overrides.getValue(video.mediaTrackGroup), result.overrides.getValue(video.mediaTrackGroup))
        assertEquals(original.preferredTextLanguages, result.preferredTextLanguages)
    }

    @Test fun ambiguousStaleUnsupportedAndInvalidIndexAreRejected() {
        val original = TrackSelectionParameters.DEFAULT
        for ((type,mime) in listOf(C.TRACK_TYPE_AUDIO to "audio/mp4a-latm", C.TRACK_TYPE_TEXT to "application/x-subrip")) {
            val g = group("choice",mime)
            assertNull(localAudioTextSelection(original,Tracks(listOf(g,g)),type,g.mediaTrackGroup))
            assertNull(localAudioTextSelection(original,Tracks.EMPTY,type,g.mediaTrackGroup))
            assertNull(localAudioTextSelection(original,Tracks(listOf(group("other",mime))),type,g.mediaTrackGroup))
            assertNull(localAudioTextSelection(original,Tracks(listOf(group("choice",mime,C.FORMAT_EXCEEDS_CAPABILITIES))),type,g.mediaTrackGroup))
            assertNull(localAudioTextSelection(original,Tracks(listOf(g)),type,g.mediaTrackGroup,-1))
            assertNull(localAudioTextSelection(original,Tracks(listOf(g)),type,g.mediaTrackGroup,1))
        }
    }

    @Test fun textOffAutoAndExplicitSelectionRetainOtherOverrides() {
        val audio = group("audio","audio/mp4a-latm")
        val text = group("text","application/x-subrip")
        val tracks = Tracks(listOf(audio,text))
        val original = TrackSelectionParameters.DEFAULT.buildUpon()
            .setOverrideForType(TrackSelectionOverride(audio.mediaTrackGroup,0))
            .setOverrideForType(TrackSelectionOverride(text.mediaTrackGroup,0)).build()
        val off = requireNotNull(localAudioTextSelection(original,tracks,C.TRACK_TYPE_TEXT,disabled=true))
        assertTrue(C.TRACK_TYPE_TEXT in off.disabledTrackTypes)
        assertFalse(off.overrides.containsKey(text.mediaTrackGroup))
        assertEquals(original.overrides.getValue(audio.mediaTrackGroup),off.overrides.getValue(audio.mediaTrackGroup))
        val auto = requireNotNull(localAudioTextSelection(off,tracks,C.TRACK_TYPE_TEXT))
        assertFalse(C.TRACK_TYPE_TEXT in auto.disabledTrackTypes)
        assertFalse(auto.overrides.containsKey(text.mediaTrackGroup))
        assertEquals(original,localAudioTextSelection(off,tracks,C.TRACK_TYPE_TEXT,text.mediaTrackGroup))
    }

    @Test fun wrongTypeAndContradictoryExplicitOffAreRejected() {
        val text = group("text","application/x-subrip")
        val tracks = Tracks(listOf(text))
        val p = TrackSelectionParameters.DEFAULT
        assertNull(localAudioTextSelection(p,tracks,C.TRACK_TYPE_VIDEO))
        assertNull(localAudioTextSelection(p,tracks,C.TRACK_TYPE_AUDIO,text.mediaTrackGroup))
        assertNull(localAudioTextSelection(p,tracks,C.TRACK_TYPE_TEXT,text.mediaTrackGroup,disabled=true))
    }
}
