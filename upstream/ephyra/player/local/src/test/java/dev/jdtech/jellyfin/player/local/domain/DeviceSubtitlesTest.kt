package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.domain.common.model.toItemId
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/** CE (#853): subtitle files loaded from the device: the check, the copy and the per-item list. */
class DeviceSubtitlesTest {
    private val root: File = Files.createTempDirectory("device-subtitles").toFile()
    private val import = DeviceSubtitleImport(root)

    @AfterEach
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun copy(name: String, text: String): DeviceSubtitleCopy =
        import.import(name) { ByteArrayInputStream(text.toByteArray()) }

    private fun copied(name: String, text: String): DeviceSubtitle =
        assertIs<DeviceSubtitleCopy.Copied>(copy(name, text)).subtitle

    @Test
    fun `a file whose name and content agree keeps its format, in any case`() {
        assertEquals(DeviceSubtitleFormat.SRT, copied("Movie.en.srt", SRT).format)
        assertEquals(DeviceSubtitleFormat.SRT, copied("MOVIE.SRT", SRT).format)
        assertEquals(DeviceSubtitleFormat.ASS, copied("Movie.ASS", ASS).format)
        assertEquals(DeviceSubtitleFormat.SSA, copied("Movie.ssa", SSA).format)
        assertEquals(DeviceSubtitleFormat.VTT, copied("Movie.Vtt", VTT).format)
    }

    @Test
    fun `the content decides the format over a wrong extension`() {
        val vtt = copied("Movie.srt", VTT)
        assertEquals(DeviceSubtitleFormat.VTT, vtt.format)
        assertTrue(vtt.path.endsWith("~.vtt"))
        assertEquals(DeviceSubtitleFormat.ASS, copied("Movie.srt", ASS).format)
        assertEquals(DeviceSubtitleFormat.SRT, copied("Movie.vtt", SRT).format)
        // An SSA script is SSA whatever it is called; an ASS one called .ssa is ASS.
        assertEquals(DeviceSubtitleFormat.SSA, copied("Movie.ass", SSA).format)
        assertEquals(DeviceSubtitleFormat.ASS, DeviceSubtitleFormat.detect("Movie.ssa", ASS))
    }

    @Test
    fun `the extension decides only when the content says nothing`() {
        assertEquals(DeviceSubtitleFormat.SRT, DeviceSubtitleFormat.detect("Movie.srt", "Hello"))
        assertNull(DeviceSubtitleFormat.detect("Movie.txt", "Hello"))
        // The cue parser then finds no cue in it.
        assertEquals(
            DeviceSubtitleFailure.NOT_SUBTITLE,
            assertIs<DeviceSubtitleCopy.Failed>(copy("Movie.srt", "Hello")).reason,
        )
    }

    @Test
    fun `a file without a known extension is read by its content`() {
        assertEquals(DeviceSubtitleFormat.SRT, copied("subtitle", SRT).format)
        assertEquals(DeviceSubtitleFormat.ASS, copied("subtitle.txt", ASS).format)
        assertEquals(DeviceSubtitleFormat.VTT, copied("document:42", VTT).format)
        assertEquals(DeviceSubtitleFormat.VTT, DeviceSubtitleFormat.detect("x", "\uFEFF$VTT"))
        assertNull(DeviceSubtitleFormat.detect("notes.txt", "Shopping list\nMilk\n"))
    }

    @Test
    fun `the copy keeps the name for the track and is named after its content`() {
        val subtitle = copied("Le film #1 (fr)?", SRT)
        assertEquals("Le film #1 (fr)?", subtitle.name)
        val file = File(subtitle.path)
        assertEquals("${subtitle.hash}~.srt", file.name)
        assertEquals(16, subtitle.hash.length)
        assertEquals(root.canonicalPath, file.parentFile!!.canonicalPath)
        assertEquals(SRT, file.readText())
        // mpv drops a title the file's path ends in: the copy's never ends in the device name.
        val named = copied("Movie.en.srt", SRT)
        assertTrue(!named.path.endsWith(named.name))
        assertEquals(subtitle.path, named.path)
    }

    @Test
    fun `a file that is not a subtitle fails as such`() {
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE),
            copy("notes.txt", "Shopping list\nMilk\n"),
        )
        // The right extension is not enough: it needs cues.
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE),
            copy("photo.srt", "\u0089PNG\r\n"),
        )
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `malformed ASS dialogue schemas are rejected without cache files or exceptions`() {
        val malformed = listOf(
            "Format: Text\nDialogue: Hello",
            "Format: Text, Start, End\nDialogue: Hello",
            "Format: Start, End, Start, Text\nDialogue: 0:00:01.00,0:00:02.00,0:00:01.00,Hello",
            "Format: Start, End, Text\nDialogue: 0:00:01.00",
            "Format: Start, End, Text\nDialogue: 0:00:01.00,bad,Hello",
            "Format: Start, End, Text\nDialogue: 0:00:02.00,0:00:01.00,Hello",
        )
        for (body in malformed) {
            val text = "[Script Info]\nScriptType: v4.00+\n[Events]\n$body\n"
            assertEquals(DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE),
                copy("malformed.ass", text))
        }
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `valid ASS text retains commas and exact cue timestamps`() {
        val text = "[Events]\nFormat: Start, End, Text\nDialogue: 0:00:01.00,0:00:03.00,İstanbul, ışık\n"
        val cue = AutoSyncSubtitleCueParser.parse(text, "test.ass").single()
        assertEquals(1000L, cue.startTimeMs)
        assertEquals(3000L, cue.endTimeMs)
        assertEquals("İstanbul, ışık", cue.text)
        assertEquals(text, File(copied("valid.ass", text).path).readText())
    }

    @Test
    fun ttmlContentAndTurkishTextArePreserved() {
        val text = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="1s" end="3s">İstanbul, ışık</p></div></body></tt>"""
        val subtitle = copied("incorrect.srt", text)
        assertEquals(DeviceSubtitleFormat.TTML, subtitle.format)
        assertTrue(subtitle.path.endsWith("~.ttml"))
        assertEquals(text, File(subtitle.path).readText(Charsets.UTF_8))
        assertEquals(DeviceSubtitleFormat.TTML, copied("test.dfxp", text).format)
        assertEquals(1000L, AutoSyncSubtitleCueParser.parse(text, "test.ttml").single().startTimeMs)
    }

    @Test
    fun ttmlRejectsMalformedXmlEntitiesWrongRootsAndConflictingEncodings() {
        val valid = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="1s" end="3s">Hello</p></div></body></tt>"""
        val invalid = listOf(
            valid.removeSuffix("</tt>"),
            valid.replace("end=\"3s\"", "end=\"0s\""),
            valid.replace(" end=\"3s\"", ""),
            valid.replace("http://www.w3.org/ns/ttml", "urn:other"),
            "<?xml version=\"1.0\" encoding=\"UTF-16\"?>" + valid,
            "<!DOCTYPE tt [<!ENTITY payload SYSTEM \"file:///does-not-exist\">]>" + valid.replace("Hello", "&payload;"),
            "<root><!--" + valid + "--></root>",
        )
        for (text in invalid) {
            assertEquals(DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE), copy("unsafe.ttml", text))
        }
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `an empty file is not a subtitle`() {
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.NOT_SUBTITLE),
            copy("empty.srt", ""),
        )
    }

    @Test
    fun `a file larger than the limit cannot be read`() {
        val small = DeviceSubtitleImport(root, maxBytes = SRT.length.toLong() - 1)
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            small.import("big.srt") { ByteArrayInputStream(SRT.toByteArray()) },
        )
        val exact = DeviceSubtitleImport(root, maxBytes = SRT.length.toLong())
        assertIs<DeviceSubtitleCopy.Copied>(
            exact.import("fits.srt") { ByteArrayInputStream(SRT.toByteArray()) },
        )
    }

    @Test
    fun `oversized provider stream consumes only the budget and one probe byte`() {
        val limit = 11
        val requests = mutableListOf<Int>()
        var consumed = 0
        val endless = object : InputStream() {
            override fun read(): Int = error("unexpected single-byte fallback")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                requests += length
                check(requests.size <= 2) { "read continued past the limit" }
                buffer.fill(65.toByte(), offset, offset + length)
                consumed += length
                return length
            }
        }
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            DeviceSubtitleImport(root, maxBytes = limit.toLong()).import("oversized.srt") { endless },
        )
        assertEquals(listOf(limit, 1), requests)
        assertEquals(limit + 1, consumed)
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `provider reporting more bytes than requested is rejected without publication`() {
        val broken = object : InputStream() {
            override fun read(): Int = error("unexpected single-byte fallback")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length + 1
        }
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            DeviceSubtitleImport(root, maxBytes = 11).import("invalid.srt") { broken },
        )
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `a file that cannot be opened or read fails as unreadable`() {
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            import.import("gone.srt") { throw IOException("gone") },
        )
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            import.import("denied.srt") { throw SecurityException("no permission") },
        )
        val broken =
            object : InputStream() {
                override fun read(): Int = throw IOException("read error")
            }
        assertEquals(
            DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            import.import("broken.srt") { broken },
        )
    }

    @Test
    fun `concurrent imports own separate staging files and publish a complete copy`() {
        val bytes = SRT.toByteArray(Charsets.UTF_8)
        val name = DeviceSubtitleImport.cacheFileName(DeviceSubtitleImport.shortHash(bytes), DeviceSubtitleFormat.SRT)
        // Model an unrelated in-flight staging file at the old shared path.
        val otherStage = File(root, "$name.partial").apply { writeText("other importer") }
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = List(2) {
                pool.submit<DeviceSubtitleCopy> {
                    DeviceSubtitleImport(root).import("same.srt") {
                        ready.countDown()
                        check(start.await(5, TimeUnit.SECONDS))
                        ByteArrayInputStream(bytes)
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val copies = futures.map { assertIs<DeviceSubtitleCopy.Copied>(it.get(10, TimeUnit.SECONDS)).subtitle }
            assertEquals(copies[0], copies[1])
            assertTrue(File(copies[0].path).readBytes().contentEquals(bytes))
            assertEquals("other importer", otherStage.readText())
            assertEquals(setOf(name, otherStage.name), root.listFiles()!!.map { it.name }.toSet())
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `nonprogressing document stream fails without spinning or publishing`() {
        var reads = 0
        val broken = object : InputStream() {
            override fun read(): Int = error("unexpected single-byte fallback")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(++reads == 1) { "read repeated without progress" }
                return 0
            }
        }
        assertEquals(DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
            import.import("stalled.srt") { broken })
        assertEquals(1, reads)
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `UTF-8 Turkish subtitle text is copied without loss`() {
        val text = "1\n00:00:01,000 --> 00:00:03,000\nİstanbul, ışık, şğüöç\n"
        val subtitle = copied("turkish.srt", text)
        assertEquals(DeviceSubtitleFormat.SRT, subtitle.format)
        assertEquals(text, File(subtitle.path).readText(Charsets.UTF_8))
    }

    @Test
    fun `explicit Turkish legacy fallback copies dotted and dotless I and Turkish consonants without collision`() {
        val text = "1\n00:00:01,000 --> 00:00:03,000\nİstanbul, ışık, şğüöç, ĞŞ\n"
        val bytes = text.toByteArray(charset("windows-1254"))
        val normal = assertIs<DeviceSubtitleCopy.Copied>(
            import.import("old.srt") { ByteArrayInputStream(bytes) },
        ).subtitle
        val turkish = assertIs<DeviceSubtitleCopy.Copied>(
            import.import("old.srt", preferTurkishLegacy = true) { ByteArrayInputStream(bytes) },
        ).subtitle
        assertEquals(text, File(turkish.path).readText(Charsets.UTF_8))
        assertEquals("old.srt", normal.name)
        assertEquals("old.srt [Windows-1254]", turkish.name)
        assertTrue(normal.hash != turkish.hash)
        assertTrue(normal.path != turkish.path)
        assertTrue(File(normal.path).readText(Charsets.UTF_8) != text)
        assertEquals(turkish, assertIs<DeviceSubtitleCopy.Copied>(
            import.import("old.srt", preferTurkishLegacy = true) { ByteArrayInputStream(bytes) },
        ).subtitle)
    }

    @Test
    fun `explicit legacy mode still honors Unicode before fallback`() {
        val text = "İstanbul ışık şğüöç"
        assertEquals(text, decodeSubtitleText(text.toByteArray(Charsets.UTF_8), true))
        val marked = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(text, decodeSubtitleText(marked, true))
    }

    @Test
    fun `Unicode and equivalent legacy fallback reuse the same device track identity`() {
        val unicode = "1\n00:00:01,000 --> 00:00:03,000\nİstanbul ışık ŞĞÜÖÇ\n"
        val equivalent = "1\n00:00:01,000 --> 00:00:03,000\nCafé crème\n"
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + unicode.toByteArray(Charsets.UTF_16LE)
        val inputs = listOf(unicode.toByteArray(), utf16, equivalent.toByteArray(charset("windows-1252")))
        val list = DeviceSubtitleList()
        for ((index, bytes) in inputs.withIndex()) {
            val name = "same-$index.srt"
            val original = assertIs<DeviceSubtitleCopy.Copied>(
                import.import(name) { ByteArrayInputStream(bytes) },
            ).subtitle
            val explicit = assertIs<DeviceSubtitleCopy.Copied>(
                import.import(name, true) { ByteArrayInputStream(bytes) },
            ).subtitle
            assertEquals(original, explicit)
            assertEquals(name, explicit.name)
            assertEquals(DeviceSubtitleList.Added.New, list.add(MOVIE, original))
            assertEquals(DeviceSubtitleList.Added.Duplicate(original), list.add(MOVIE, explicit))
        }
        assertEquals(3, list.of(MOVIE).size)
        assertEquals(3, root.listFiles()!!.size)
    }

    @Test
    fun `corrected and original legacy tracks remain distinguishable when one is not listed`() {
        val text = "1\n00:00:01,000 --> 00:00:03,000\nİstanbul ışık ŞĞ\n"
        val bytes = text.toByteArray(charset("windows-1254"))
        val normal = assertIs<DeviceSubtitleCopy.Copied>(
            import.import("old.srt") { ByteArrayInputStream(bytes) },
        ).subtitle
        val corrected = assertIs<DeviceSubtitleCopy.Copied>(
            import.import("old.srt", true) { ByteArrayInputStream(bytes) },
        ).subtitle
        val names = listOf(normal.name, corrected.name)
        assertNull(deviceSubtitleTrack(listOf(normal.name), names, 1))
        assertEquals(0, deviceSubtitleTrack(listOf(corrected.name), names, 1))
        assertNull(deviceSubtitleTrack(listOf(corrected.name), names, 0))
        assertEquals(2, deviceSubtitleTrack(listOf("English", normal.name, corrected.name), names, 1))
    }

    @Test
    fun `a Windows-1252 SRT is copied as UTF-8`() {
        val text = "1\r\n00:00:01,000 --> 00:00:02,000\r\nCaf\u00e9 cr\u00e8me \u20ac5\r\n"
        val bytes = text.toByteArray(charset("windows-1252"))
        val subtitle =
            assertIs<DeviceSubtitleCopy.Copied>(
                    import.import("old.srt") { ByteArrayInputStream(bytes) },
                )
                .subtitle

        assertEquals(text, File(subtitle.path).readText(Charsets.UTF_8))
        // The hash is the original file's.
        assertEquals(DeviceSubtitleImport.shortHash(bytes), subtitle.hash)
    }

    @Test
    fun `a UTF-16 SRT with a byte order mark is copied as UTF-8 without it`() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nCaf\u00e9\n"
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val subtitle =
            assertIs<DeviceSubtitleCopy.Copied>(
                    import.import("utf16.srt") { ByteArrayInputStream(le) },
                )
                .subtitle

        val copy = File(subtitle.path).readBytes()
        assertTrue(copy.contentEquals(text.toByteArray(Charsets.UTF_8)), "UTF-8, no mark")
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        assertEquals(text, decodeSubtitleText(be))
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        assertEquals(text, decodeSubtitleText(utf8Bom))
    }

    @Test
    fun `a copy that is there is not written again`() {
        val subtitle = copied("a.srt", SRT)
        val file = File(subtitle.path)
        file.setLastModified(1_000L)

        assertEquals(subtitle.path, copied("a again.srt", SRT).path)
        assertEquals(1_000L, file.lastModified())
        assertTrue(root.listFiles()!!.none { it.name.endsWith(".partial") })
    }

    @Test
    fun `delete removes the copy, and nothing outside the cache`() {
        val subtitle = copied("a.srt", SRT)
        val outside = File.createTempFile("not-ours", ".srt").apply { writeText(SRT) }
        try {
            import.delete(outside.absolutePath)
            assertTrue(outside.exists())
            import.delete(subtitle.path)
            assertTrue(!File(subtitle.path).exists())
        } finally {
            outside.delete()
        }
    }

    @Test
    fun `a file is added once per item, and the same content again is the same track`() {
        val list = DeviceSubtitleList()
        val first = copied("a.srt", SRT)
        val again = copied("a copy.srt", SRT)
        val other = copied("b.vtt", VTT)

        assertEquals(DeviceSubtitleList.Added.New, list.add(MOVIE, first))
        assertEquals(DeviceSubtitleList.Added.Duplicate(first), list.add(MOVIE, again))
        assertEquals(DeviceSubtitleList.Added.New, list.add(MOVIE, other))
        assertEquals(listOf(first, other), list.of(MOVIE))
        assertEquals(emptyList(), list.of(EPISODE))
    }

    @Test
    fun `an item keeps its files while another item plays`() {
        val list = DeviceSubtitleList()
        val subtitle = copied("a.srt", SRT)
        list.add(MOVIE, subtitle)
        // The same content on another item is the same copy, and a track of that item too.
        assertEquals(DeviceSubtitleList.Added.New, list.add(EPISODE, copied("b.srt", SRT)))

        assertEquals(listOf(subtitle), list.of(MOVIE))
    }

    @Test
    fun `a device file's track is found at the end of the track list`() {
        val names = listOf("a.srt", "b.srt")
        // The stream's English track, an external file, then the two device files.
        val labels = listOf("English", "External", "a.srt", "b.srt")
        assertEquals(2, deviceSubtitleTrack(labels, names, 0))
        assertEquals(3, deviceSubtitleTrack(labels, names, 1))
        // A stream track with the same name as a device file is not it.
        assertEquals(2, deviceSubtitleTrack(listOf("b.srt", "a.srt", "b.srt"), names, 1))
        // A device file the engine left out: the other is still found by its name.
        assertEquals(1, deviceSubtitleTrack(listOf("English", "a.srt"), names, 0))
        // Not listed yet.
        assertNull(deviceSubtitleTrack(listOf("English"), names, 1))
        assertNull(deviceSubtitleTrack(labels, emptyList(), 0))
    }

    companion object {
        private val MOVIE = "0f8fad5b-d9cb-469f-a165-70867728950e".toItemId()
        private val EPISODE = "7c9e6679-7425-40de-944b-e07fc1f90ae7".toItemId()

        private const val SRT =
            "1\n00:00:01,000 --> 00:00:02,500\nHello\n\n" +
                "2\n00:00:03,000 --> 00:00:04,000\nWorld\n"
        private const val VTT = "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHello\n"
        private const val ASS =
            "[Script Info]\nScriptType: v4.00+\n\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,Hello\n"
        private val SSA = ASS.replace("ScriptType: v4.00+", "ScriptType: v4.00")
    }
}
