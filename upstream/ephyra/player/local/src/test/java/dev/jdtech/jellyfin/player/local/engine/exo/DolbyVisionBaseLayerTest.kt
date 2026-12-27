package dev.jdtech.jellyfin.player.local.engine.exo

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import dev.jdtech.jellyfin.domain.playback.model.DolbyVisionLimit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/**
 * A Dolby Vision profile 7 track plays its HDR10 base layer when the device has no profile 7 path.
 */
class DolbyVisionBaseLayerTest {

    private val hdr10 =
        ColorInfo.Builder()
            .setColorSpace(C.COLOR_SPACE_BT2020)
            .setColorTransfer(C.COLOR_TRANSFER_ST2084)
            .setColorRange(C.COLOR_RANGE_LIMITED)
            .build()

    private fun dolbyVision(codecs: String) =
        Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs(codecs)
            .setWidth(3840)
            .setHeight(2160)
            .setColorInfo(hdr10)
            .setInitializationData(listOf(byteArrayOf(0, 0, 0, 1, 0x40)))
            .build()

    private val profile7 = dolbyVision("dvhe.07.06")
    private val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).build()

    @Test
    fun `only profile 7 is recognised`() {
        assertTrue(DolbyVisionBaseLayer.isProfile7(profile7))
        assertTrue(DolbyVisionBaseLayer.isProfile7(dolbyVision("dvh1.07.06")))
        assertFalse(DolbyVisionBaseLayer.isProfile7(dolbyVision("dvhe.08.06")))
        assertFalse(DolbyVisionBaseLayer.isProfile7(dolbyVision("dvhe.05.06")))
        assertFalse(
            DolbyVisionBaseLayer.isProfile7(
                profile7.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
            ),
        )
    }

    @Test
    fun `the base layer is HEVC with the stream's picture and colour`() {
        val baseLayer = DolbyVisionBaseLayer.asBaseLayer(profile7)

        assertEquals(MimeTypes.VIDEO_H265, baseLayer.sampleMimeType)
        assertNull(baseLayer.codecs)
        assertEquals(hdr10, baseLayer.colorInfo)
        assertEquals(3840, baseLayer.width)
        assertEquals(profile7.initializationData, baseLayer.initializationData)
    }

    @Test
    fun `without a profile 7 path the video track is announced as HEVC`() {
        val output = RecordingOutput()

        extract(playsProfile7 = false, output, profile7)

        assertEquals(MimeTypes.VIDEO_H265, output.formats.getValue(0).sampleMimeType)
        assertSame(audio, output.formats.getValue(1))
    }

    @Test
    fun `with a profile 7 path the track stays Dolby Vision`() {
        val output = RecordingOutput()

        extract(playsProfile7 = true, output, profile7)

        assertSame(profile7, output.formats.getValue(0))
    }

    @Test
    fun `native profile 7 selection respects known dimensions and frame rate`() {
        val limit = DolbyVisionLimit(1920, 1080, 24)
        val fhd = profile7.buildUpon().setWidth(1920).setHeight(1080).setFrameRate(23.976f).build()
        assertTrue(DolbyVisionBaseLayer.withinReportedLimit(fhd, limit))
        assertTrue(DolbyVisionBaseLayer.withinReportedLimit(fhd.buildUpon().setFrameRate(24f).build(), limit))
        assertFalse(DolbyVisionBaseLayer.withinReportedLimit(fhd.buildUpon().setFrameRate(25f).build(), limit))
        assertFalse(DolbyVisionBaseLayer.withinReportedLimit(fhd.buildUpon().setWidth(1921).build(), limit))
        assertFalse(DolbyVisionBaseLayer.withinReportedLimit(fhd.buildUpon().setHeight(1081).build(), limit))
        assertTrue(DolbyVisionBaseLayer.withinReportedLimit(fhd.buildUpon().setFrameRate(Format.NO_VALUE.toFloat()).build(), limit))
        assertFalse(DolbyVisionBaseLayer.withinReportedLimit(profile7, limit))
    }

    @Test
    fun `the extractor passes each format to the native admission policy`() {
        val output = RecordingOutput()
        val limit = DolbyVisionLimit(1920, 1080, 24)
        val fhd = profile7.buildUpon().setWidth(1920).setHeight(1080).setFrameRate(24f).build()
        val formats = mutableListOf<Format>()
        for (video in listOf(fhd, profile7)) {
            DolbyVisionBaseLayer.Factory(ExtractorsFactory { arrayOf(FakeExtractor(video, audio)) }) { actual ->
                formats.add(actual)
                DolbyVisionBaseLayer.withinReportedLimit(actual, limit)
            }.createExtractors().single().init(output)
            assertEquals(if (video === fhd) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265,
                output.formats.getValue(0).sampleMimeType)
            assertSame(audio, output.formats.getValue(1))
        }
        assertEquals(listOf(fhd, profile7), formats)
    }

    @Test
    fun `other Dolby Vision profiles are left to media3`() {
        val profile8 = dolbyVision("dvhe.08.06")
        val output = RecordingOutput()

        extract(playsProfile7 = false, output, profile8)

        assertSame(profile8, output.formats.getValue(0))
    }

    @Test
    fun `the extractor underneath is still the delegate's`() {
        val inner = FakeExtractor(profile7, audio)
        val factory = DolbyVisionBaseLayer.Factory(ExtractorsFactory { arrayOf(inner) }) { false }

        assertSame(inner, factory.createExtractors().single().underlyingImplementation)
    }

    private fun extract(playsProfile7: Boolean, output: RecordingOutput, video: Format) {
        val factory =
            DolbyVisionBaseLayer.Factory(
                ExtractorsFactory { arrayOf(FakeExtractor(video, audio)) },
            ) {
                playsProfile7
            }
        factory.createExtractors().single().init(output)
    }

    /** Declares a video and an audio track on init, as an mkv's track list does. */
    private class FakeExtractor(private val video: Format, private val audio: Format) : Extractor {
        override fun sniff(input: ExtractorInput) = true

        override fun init(output: ExtractorOutput) {
            output.track(0, C.TRACK_TYPE_VIDEO).format(video)
            output.track(1, C.TRACK_TYPE_AUDIO).format(audio)
            output.endTracks()
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder) =
            Extractor.RESULT_END_OF_INPUT

        override fun seek(position: Long, timeUs: Long) = Unit

        override fun release() = Unit
    }

    private class RecordingOutput : ExtractorOutput {
        val formats = mutableMapOf<Int, Format>()

        override fun track(id: Int, type: Int): TrackOutput =
            object : TrackOutput {
                override fun format(format: Format) {
                    formats[id] = format
                }

                override fun sampleData(
                    input: DataReader,
                    length: Int,
                    allowEndOfInput: Boolean,
                    sampleDataPart: Int,
                ) = length

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
                    Unit

                override fun sampleMetadata(
                    timeUs: Long,
                    flags: Int,
                    size: Int,
                    offset: Int,
                    cryptoData: TrackOutput.CryptoData?,
                ) = Unit
            }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit
    }
}
