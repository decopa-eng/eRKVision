package dev.jdtech.jellyfin.metadata.tmdb

import java.nio.file.Files
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class TmdbArtworkCacheTest {
    @TempDir lateinit var dir: Path
    private var now = 10000L
    private fun cache(maxBytes: Long = 64, maxEntries: Int = 3, ttl: Long = 5000) =
        TmdbArtworkCache(dir.resolve("art").toFile(), { now }, maxBytes, 32, maxEntries, ttl)
    private fun url(name: String) = "https://image.tmdb.org/t/p/w500/$name.jpg"
    private fun image(marker: Int) = byteArrayOf(-1, -40, -1, marker.toByte(), 0, 0, -1, -39)

    @Test fun existingSha256FileNamesRemainReadableAndWritable() {
        val root = dir.resolve("art")
        Files.createDirectory(root)
        val existing = root.resolve("ea2eddeae778a1719901ba6e8324b047ce8071081ed6d230658264ec485b3617.art")
        Files.write(existing, image(1))
        Files.setLastModifiedTime(existing, java.nio.file.attribute.FileTime.fromMillis(now))
        val c = cache()
        assertContentEquals(image(1), c.read(url("poster")))
        c.put(url("poster"), image(2))
        c.put(url("another"), image(3))
        assertContentEquals(image(2), Files.readAllBytes(existing))
        assertContentEquals(image(3), Files.readAllBytes(root.resolve(
            "cecd56a3e49ea595eb81e3ba1038f3ad71f8de0124e64a32261e264e40584ff5.art",
        )))
        assertEquals(2, root.toFile().listFiles()!!.size)
    }

    @Test fun artworkReopensWithoutNetworkAndExpires() {
        cache().put(url("poster"), image(1))
        assertContentEquals(image(1), cache().read(url("poster")))
        now += 5001
        assertNull(cache().read(url("poster")))
    }

    @Test fun countAndByteQuotaEvictOldestOnly() {
        val c = cache(maxBytes = 32, maxEntries = 3)
        repeat(4) { n -> c.put(url("poster$n"), image(n)); now++ }
        assertNull(c.read(url("poster0")))
        assertContentEquals(image(3), c.read(url("poster3")))
        val big = image(7).copyOf(32)
        c.put(url("big"), big)
        assertNull(c.read(url("poster3")))
        assertContentEquals(big, c.read(url("big")))
    }

    @Test fun rejectUnsafeUrlAndInvalidBytesWithoutMutation() {
        val c = cache()
        c.put(url("valid"), image(1))
        for (invalid in listOf("http://image.tmdb.org/t/p/w500/a.jpg",
            "https://evil.invalid/t/p/w500/a.jpg", "https://image.tmdb.org/t/p/w500/../a.jpg",
            url("a") + "?token=secret", "https://image.tmdb.org:8443/t/p/w500/a.jpg")) {
            assertFails { c.put(invalid, image(2)) }
        }
        assertFails { c.put(url("valid"), ByteArray(33)) }
        assertFails { c.put(url("valid"), byteArrayOf(1, 2, 3)) }
        assertContentEquals(image(1), c.read(url("valid")))
    }

    @Test fun boundedReadReturnsExactBytesAtLimitAndRejectsChangedLength() {
        val bytes = image(9).copyOf(32)
        assertContentEquals(bytes, readExactArtwork(bytes.inputStream(), 32, 32))
        assertNull(readExactArtwork(bytes.inputStream(), 31, 32))
        assertNull(readExactArtwork(bytes.inputStream(), 33, 64))
        assertNull(readExactArtwork(bytes.inputStream(), 33, 32))
        assertNull(readExactArtwork(bytes.inputStream(), 0, 32))
    }

    @Test fun boundedReadHandlesFragmentedInputAndRejectsZeroProgress() {
        val expected = image(5)
        val fragmented = object : java.io.ByteArrayInputStream(expected) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(2, len))
        }
        assertContentEquals(expected, readExactArtwork(fragmented, expected.size, 32))
        val stalled = object : java.io.InputStream() {
            override fun read(): Int = error("single-byte read must not follow zero progress")
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertNull(readExactArtwork(stalled, expected.size, 32))
    }

    @Test fun replacementAndClearAreScoped() {
        val c = cache()
        val unrelated = dir.resolve("unrelated").toFile().apply { writeText("keep") }
        c.put(url("same"), image(1))
        c.put(url("same"), image(2))
        assertContentEquals(image(2), cache().read(url("same")))
        c.clear()
        assertNull(cache().read(url("same")))
        assertEquals("keep", unrelated.readText())
    }

    @Test fun abandonedAtomicWriteIsRecoveredButForeignFileIsNotRemoved() {
        val c = cache()
        c.put(url("valid"), image(1))
        val root = dir.resolve("art")
        val pending = root.resolve(".art-123.pending")
        Files.write(pending, byteArrayOf(1))
        val foreign = root.resolve("foreign")
        Files.writeString(foreign, "keep")
        assertFails { c.read(url("valid")) }
        assertTrue(Files.exists(pending))
        Files.delete(foreign)
        assertContentEquals(image(1), c.read(url("valid")))
        assertFalse(Files.exists(pending))
    }

    @Test fun unexpectedFileOrSymlinkFailsClosed() {
        val c = cache()
        c.put(url("valid"), image(1))
        val root = dir.resolve("art")
        val foreign = root.resolve("not-owned")
        Files.writeString(foreign, "keep")
        assertFails { c.clear() }
        assertEquals("keep", Files.readString(foreign))
        Files.delete(foreign)
        val outside = dir.resolve("outside")
        Files.writeString(outside, "untouched")
        Files.createSymbolicLink(root.resolve("f".repeat(64) + ".art"), outside)
        assertFails { c.clear() }
        assertEquals("untouched", Files.readString(outside))
    }
}
