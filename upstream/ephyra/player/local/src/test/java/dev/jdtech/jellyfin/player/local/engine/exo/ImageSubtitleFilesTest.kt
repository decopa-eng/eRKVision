package dev.jdtech.jellyfin.player.local.engine.exo

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * #613: the files the test server delivers for the image tracks of "Image Subs Movie" while it
 * transcodes, saved as they came: the PGS track as a `.sup` file and the VobSub track as a Matroska
 * file. Both show a white bar for 4 of every 5 seconds, from 0 to 120 s (tools/test-server/pgs.py).
 * Loaded on their own, each file reached media3's parser as one sample, which drew nothing.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
class ImageSubtitleFilesTest {

    @Test
    fun `a sup file gives every picture at its own time, each cleared by the next`() {
        val cues = parse("image-subs-movie.sup", MimeTypes.APPLICATION_PGS)

        assertEquals(48, cues.size)
        val shown = cues.filterIndexed { index, _ -> index % 2 == 0 }
        val cleared = cues.filterIndexed { index, _ -> index % 2 == 1 }
        assertEquals((0 until 24).map { it * 5_000_000L }, shown.map { it.startTimeUs })
        assertEquals(
            (0 until 24).map { it * 5_000_000L + 4_000_000L },
            cleared.map { it.startTimeUs },
        )
        assertTrue(shown.all { it.cues.single().bitmap?.width == 320 })
        assertTrue(cleared.all { it.cues.isEmpty() })
        // Each lasts until the next: ExoPlayer showed none of them without a duration.
        assertEquals(
            List(47) { if (it % 2 == 0) 4_000_000L else 1_000_000L } + C.TIME_UNSET,
            cues.map { it.durationUs },
        )
    }

    @Test
    fun `a matroska file with a vobsub track gives its pictures with their times`() {
        val cues =
            parse("image-subs-movie-vobsub.mks", MimeTypes.APPLICATION_VOBSUB).filter {
                it.cues.isNotEmpty()
            }

        assertEquals((0 until 24).map { it * 5_000_000L }, cues.map { it.startTimeUs })
        cues.forEach { assertNotNull(it.cues.single().bitmap) }
    }

    @Test
    fun `a last picture that nothing clears still shows`() {
        // Without a duration ExoPlayer would not show it from a file loaded on its own.
        val cues = mutableListOf<CuesWithTiming>()
        val timing = LastingUntilNext { cues += it }
        timing.add(CuesWithTiming(emptyList(), 0, C.TIME_UNSET))
        timing.add(CuesWithTiming(listOf(Cue.Builder().setText("x").build()), 3, C.TIME_UNSET))
        timing.finish()

        assertEquals(listOf(3L), cues.dropLast(1).map { it.durationUs })
        assertTrue(cues.last().durationUs > 10L * 60 * 60 * 1_000_000)
    }

    @Test
    fun `a picture still showing at the start time comes first, the earlier ones last`() {
        val cues = listOf(0L, 4L, 5L, 9L).map { CuesWithTiming(emptyList(), it, 1) }
        fun order(options: SubtitleParser.OutputOptions): List<Long> {
            val out = mutableListOf<Long>()
            val ordered = OrderedOutput(options) { out += it.startTimeUs }
            val timing = LastingUntilNext(ordered::accept)
            cues.forEach { timing.add(CuesWithTiming(it.cues, it.startTimeUs, C.TIME_UNSET)) }
            timing.finish()
            ordered.finish()
            return out
        }

        assertEquals(listOf(5L, 9L), order(SubtitleParser.OutputOptions.onlyCuesAfter(6)))
        assertEquals(
            listOf(5L, 9L, 0L, 4L),
            order(SubtitleParser.OutputOptions.cuesAfterThenRemainingCuesBefore(6)),
        )
    }

    @Test
    fun `huge declared sample length reads bounded chunks and preserves actual bytes`() {
        val output = CueTrackOutput()
        output.format(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(4, 5)
        fun readBytes(bytes: ByteArray) = DataReader { buffer, offset, length ->
            assertTrue(length in bytes.size..64 * 1024)
            bytes.copyInto(buffer, offset)
            bytes.size
        }
        assertEquals(first.size, output.sampleData(readBytes(first), Int.MAX_VALUE, false, 0))
        assertEquals(second.size, output.sampleData(readBytes(second), Int.MAX_VALUE, false, 0))
        output.sampleMetadata(10L, C.BUFFER_FLAG_KEY_FRAME, 3, 2, null)
        output.sampleMetadata(20L, C.BUFFER_FLAG_KEY_FRAME, 2, 0, null)
        assertEquals(listOf(10L, 20L), output.samples.map { it.timeUs })
        assertContentEquals(first, output.samples[0].data)
        assertContentEquals(second, output.samples[1].data)
    }

    @Test
    fun `invalid sample reads and metadata fail before buffer mutation`() {
        val output = CueTrackOutput()
        output.format(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        val untouched = DataReader { _, _, _ -> error("must not read") }
        assertEquals(0, output.sampleData(untouched, 0, false, 0))
        assertFailsWith<IOException> { output.sampleData(untouched, -1, false, 0) }
        for (invalid in listOf(0, -2, Int.MAX_VALUE)) {
            assertFailsWith<IOException> {
                output.sampleData(DataReader { _, _, _ -> invalid }, 4, false, 0)
            }
        }
        assertEquals(C.RESULT_END_OF_INPUT, output.sampleData(DataReader { _, _, _ -> -1 }, 4, true, 0))
        assertFailsWith<IOException> {
            output.sampleData(ParsableByteArray(byteArrayOf(1)), Int.MAX_VALUE, 0)
        }
        output.sampleData(ParsableByteArray(byteArrayOf(7, 8)), 2, 0)
        assertFailsWith<IOException> { output.sampleMetadata(0L, 0, Int.MAX_VALUE, 1, null) }
        assertFailsWith<IOException> { output.sampleMetadata(0L, 0, 1, -1, null) }
        assertTrue(output.samples.isEmpty())
        output.sampleMetadata(1L, 0, 2, 0, null)
        assertContentEquals(byteArrayOf(7, 8), output.samples.single().data)
    }

    private fun parse(resource: String, mimeType: String): List<CuesWithTiming> {
        val data = javaClass.getResourceAsStream("/subtitles/$resource")!!.use { it.readBytes() }
        // What a subtitle loaded as a file of its own has: the type, nothing from a container.
        val format = Format.Builder().setSampleMimeType(mimeType).build()
        val factory = ImageSubtitleParserFactory()
        assertTrue(factory.supportsFormat(format))
        val cues = mutableListOf<CuesWithTiming>()
        factory.create(format).parse(data, SubtitleParser.OutputOptions.allCues()) { cues += it }
        return cues
    }
}
