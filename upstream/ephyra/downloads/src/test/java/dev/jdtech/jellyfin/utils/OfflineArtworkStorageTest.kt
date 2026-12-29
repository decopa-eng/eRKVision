package dev.jdtech.jellyfin.utils

import android.app.Application
import dev.jdtech.jellyfin.data.files.DownloadedFilesOnDisk
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.work.ArtworkTransfer
import dev.jdtech.jellyfin.work.fetchArtwork
import dev.jdtech.jellyfin.work.artworkDirectory
import dev.jdtech.jellyfin.work.cachedArtwork
import dev.jdtech.jellyfin.work.publishArtwork
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class OfflineArtworkStorageTest {
    private val context = RuntimeEnvironment.getApplication()
    private val item = "00000000-0000-0000-0000-000000000040"
    private val files = DownloadedFilesOnDisk(context)
    private val id = item.toItemId()
    private val bytes = ByteArray(100_000) { (it % 251).toByte() }

    @Test
    fun `complete artwork is published once and visible to offline readers`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "primary")
        assertFalse(files.hasImage(id, "primary"))
        assertTrue(publishArtwork(file, bytes.inputStream(), bytes.size.toLong()))
        assertTrue(cachedArtwork(file))
        assertTrue(files.hasImage(id, "primary"))
        assertTrue(file.readBytes().contentEquals(bytes))
        assertTrue(publishArtwork(file, byteArrayOf(1).inputStream(), 1))
        assertTrue(file.readBytes().contentEquals(bytes))
        assertEquals(listOf("primary"), dir.list()!!.toList())
    }

    @Test
    fun `empty and mismatched length bodies never appear as cached artwork`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "backdrop")
        for ((body, length) in listOf(ByteArray(0) to 0L, bytes to (bytes.size + 1L), bytes to 1L)) {
            assertFalse(publishArtwork(file, body.inputStream(), length))
            assertFalse(file.exists())
            assertFalse(files.hasImage(id, "backdrop"))
            assertTrue(dir.list()!!.isEmpty())
        }
        assertTrue(publishArtwork(file, bytes.inputStream(), -1L))
        assertTrue(files.hasImage(id, "backdrop"))
    }

    @Test
    fun `interrupted writes leave no visible file and can be retried`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "primary").apply { createNewFile() }
        val broken = object : InputStream() {
            private var first = true
            override fun read(): Int = throw IOException("synthetic read failure")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!first) throw IOException("synthetic read failure")
                first = false
                b[off] = 42
                return 1
            }
        }
        assertFailsWith<IOException> { publishArtwork(file, broken, 2L) }
        assertEquals(0L, file.length())
        assertFalse(files.hasImage(id, "primary"))
        assertEquals(listOf("primary"), dir.list()!!.toList())
        assertTrue(publishArtwork(file, bytes.inputStream(), bytes.size.toLong()))
        assertTrue(file.readBytes().contentEquals(bytes))
    }

    @Test
    fun `linked artwork leaf and directories cannot masquerade as valid cache files`() {
        val outside = File(context.cacheDir, "outside-artwork").apply { mkdirs() }
        val target = File(outside, "primary").apply { writeText("keep") }
        val base = File(context.filesDir, "images").apply { mkdirs() }
        val link = File(base, item)
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            assertNull(artworkDirectory(context.filesDir, item))
            assertFalse(files.hasImage(id, "primary"))
        } finally {
            Files.deleteIfExists(link.toPath())
        }
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "primary")
        Files.createSymbolicLink(file.toPath(), target.toPath())
        try {
            assertFalse(cachedArtwork(file))
            assertFalse(files.hasImage(id, "primary"))
            assertFalse(publishArtwork(file, bytes.inputStream(), bytes.size.toLong()))
            assertEquals("keep", target.readText())
            assertTrue(Files.isSymbolicLink(file.toPath()))
        } finally {
            Files.deleteIfExists(file.toPath())
        }
        file.mkdir()
        assertFalse(files.hasImage(id, "primary"))
        assertFalse(publishArtwork(file, bytes.inputStream(), bytes.size.toLong()))
    }

    @Test
    fun `opaque item and image names cannot escape the artwork directory`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val outside = File(dir.parentFile, "outside").apply { writeText("keep") }
        assertFalse(files.hasImage(id, "../outside"))
        for (name in listOf("", ".", "..", "../escape", "a/b", "a\\b", "a\u0000b")) {
            assertNull(artworkDirectory(context.filesDir, name))
        }
        assertEquals("keep", outside.readText())
    }

    @Test
    fun `HTTP artwork fetch rejects partial responses and keeps the retry policy`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "primary")
        var code = 206
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            assertNull(chain.request().header("Range"))
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Synthetic artwork response")
                .apply { if (code == 206) header("Content-Range", "bytes 0-99999/200000") }
                .body(bytes.toResponseBody())
                .build()
        }.build()
        val url = "https://artwork.invalid/primary"
        for ((status, outcome) in listOf(
            206 to ArtworkTransfer.SKIP, 204 to ArtworkTransfer.SKIP,
            404 to ArtworkTransfer.SKIP, 408 to ArtworkTransfer.RETRY, 503 to ArtworkTransfer.RETRY,
        )) {
            code = status
            assertEquals(outcome, fetchArtwork(client, file, url))
            assertFalse(files.hasImage(id, "primary"))
            assertTrue(dir.list()!!.isEmpty())
        }
        code = 200
        assertEquals(ArtworkTransfer.COMPLETE, fetchArtwork(client, file, url))
        assertTrue(file.readBytes().contentEquals(bytes))
        assertEquals(6, requests)
        assertEquals(ArtworkTransfer.COMPLETE, fetchArtwork(client, file, url))
        assertEquals(6, requests)
    }

    @Test
    fun `declared length overrun stops consuming the body and removes staging file`() {
        val dir = assertNotNull(artworkDirectory(context.filesDir, item))
        val file = File(dir, "backdrop")
        var reads = 0
        val overlong = object : InputStream() {
            override fun read(): Int = error("Expected buffered read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                check(reads == 1) { "Read continued after declared length was exceeded" }
                b[off] = 1
                b[off + 1] = 2
                return 2
            }
        }
        assertFalse(publishArtwork(file, overlong, 1L))
        assertEquals(1, reads)
        assertFalse(files.hasImage(id, "backdrop"))
        assertTrue(dir.list()!!.isEmpty())
    }

}
