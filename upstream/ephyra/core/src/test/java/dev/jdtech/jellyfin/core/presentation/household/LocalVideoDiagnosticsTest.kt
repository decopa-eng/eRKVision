package dev.jdtech.jellyfin.core.presentation.household

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ColorInfo
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.core.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@OptIn(UnstableApi::class)
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class LocalVideoDiagnosticsTest {
    @Test
    fun knownFormatMetadataIsPreservedWithoutInferringOutput() {
        val info = localVideoTrackInfo(Format.Builder()
            .setSampleMimeType("video/hevc")
            .setCodecs("hvc1")
            .setWidth(3840)
            .setHeight(2160)
            .setFrameRate(23.976f)
            .setAverageBitrate(45_000_000)
            .build())
        assertEquals(LocalVideoTrackInfo("video/hevc", "hvc1", 3840, 2160, 23.976f, 45_000_000, null), info)
    }

    @Test
    fun unknownMetadataStaysUnknown() {
        val info = localVideoTrackInfo(Format.Builder().build())
        assertNull(info.mime)
        assertNull(info.frameRate)
        assertNull(info.averageBitrate)
        assertNull(info.transfer)
        assertEquals(R.string.erk_audio_unknown, localVideoTransferLabel(null))
    }

    @Test
    fun transferLabelsDoNotInferHdrBrandOrDisplayMode() {
        assertEquals(R.string.erk_video_transfer_pq, localVideoTransferLabel(C.COLOR_TRANSFER_ST2084))
        assertEquals(R.string.erk_video_transfer_hlg, localVideoTransferLabel(C.COLOR_TRANSFER_HLG))
        assertEquals(R.string.erk_video_transfer_sdr, localVideoTransferLabel(C.COLOR_TRANSFER_SDR))
    }

    @Test
    fun displayModeDoesNotConfuseInvalidValuesWithReportedResolution() {
        assertEquals("1920 × 1080 · 23.976 Hz", displayModeDescription(1920, 1080, 23.976f))
        assertEquals("3840 × 2160 · 60.0 Hz", displayModeDescription(3840, 2160, 60f))
        assertNull(displayModeDescription(0, 1080, 60f))
        assertNull(displayModeDescription(1920, 1080, Float.NaN))
        assertNull(displayModeDescription(1920, 1080, 0f))
    }

    @Test
    fun hdrTypesAreDeduplicatedWithoutInferringActiveHdr() {
        assertEquals(emptyList<String>(), displayHdrLabels(intArrayOf()))
        assertEquals(listOf("Dolby Vision", "HDR10", "HLG", "HDR10+", "#99"),
            displayHdrLabels(intArrayOf(4, 2, 3, 1, 2, 99)))
    }

    @Test
    fun reportedBitDepthIsIndependentOfTransferAndUnknownIsNotEightBit() {
        val color = ColorInfo.Builder().setLumaBitdepth(10).setChromaBitdepth(12)
            .setColorTransfer(C.COLOR_TRANSFER_SDR).build()
        val info = localVideoTrackInfo(Format.Builder().setColorInfo(color).build())
        assertEquals(10, info.lumaBitDepth)
        assertEquals(12, info.chromaBitDepth)
        assertEquals(C.COLOR_TRANSFER_SDR, info.transfer)
        val unset = localVideoTrackInfo(Format.Builder().setColorInfo(ColorInfo.Builder().build()).build())
        assertNull(unset.lumaBitDepth)
        assertNull(unset.chromaBitDepth)
        assertNull(unset.transfer)
    }

    private fun videoGroup(id: String, selected: BooleanArray,
        support: IntArray = IntArray(selected.size) { C.FORMAT_HANDLED }): Tracks.Group {
        val formats = Array(selected.size) { i ->
            Format.Builder().setId("$id-$i").setSampleMimeType("video/hevc")
                .setWidth(1920 + i * 1920).setHeight(1080 + i * 1080).build()
        }
        return Tracks.Group(TrackGroup(id, *formats), selected.size > 1,
            support, selected)
    }

    @Test
    fun onlyOneSelectedVideoRepresentationIsReported() {
        assertEquals(3840, selectedVideo(Tracks(listOf(videoGroup("video", booleanArrayOf(false,true)))))?.width)
        assertNull(selectedVideo(Tracks(listOf(videoGroup("video", booleanArrayOf(false,false))))))
        assertNull(selectedVideo(Tracks.EMPTY))
    }

    @Test
    fun adaptiveOrMultipleGroupSelectionDoesNotInventCurrentRepresentation() {
        assertNull(selectedVideo(Tracks(listOf(videoGroup("adaptive", booleanArrayOf(true,true))))))
        assertNull(selectedVideo(Tracks(listOf(videoGroup("a", booleanArrayOf(true)),
            videoGroup("b", booleanArrayOf(true))))))
    }

    @Test
    fun unsupportedSelectedVideoDoesNotClaimCurrentRepresentation() {
        val unsupported = videoGroup("unsupported", booleanArrayOf(true),
            intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertNull(selectedVideo(Tracks(listOf(unsupported))))
        val supported = videoGroup("supported", booleanArrayOf(true))
        assertNull(selectedVideo(Tracks(listOf(supported, unsupported))))
        val unselected = videoGroup("unselected", booleanArrayOf(false),
            intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertEquals(1920, selectedVideo(Tracks(listOf(unselected, supported)))?.width)
    }

}
