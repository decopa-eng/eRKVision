package dev.jdtech.jellyfin.film.presentation.home

import android.app.Application
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class HomeCacheDiskTest {
    @TempDir lateinit var dir: File
    private val server = "server".toServerId()
    private val alice = "alice".toUserId()
    private val bob = "bob".toUserId()

    @Test
    fun `concurrent refreshes preserve complete account records and no temporary files`() = runBlocking {
        val cache = HomeCache(dir)
        val payloads = (0..15).map { index -> List(128) { "row-$index-$it" } }
        cache.write(server, alice, HomeState(rowOrder = payloads.first()))
        cache.write(server, bob, HomeState(rowOrder = listOf("bob-only")))
        val writers = payloads.map { rows ->
            async { cache.write(server, alice, HomeState(rowOrder = rows)) }
        }
        val readers = (0..15).map {
            async {
                assertTrue(assertNotNull(cache.read(server, alice)).rowOrder in payloads)
                assertEquals(listOf("bob-only"), assertNotNull(cache.read(server, bob)).rowOrder)
            }
        }
        writers.awaitAll()
        readers.awaitAll()
        assertTrue(assertNotNull(cache.read(server, alice)).rowOrder in payloads)
        assertEquals(2, dir.listFiles()!!.size)
        assertTrue(dir.listFiles()!!.all { it.extension == "json" })
        cache.clear()
        assertNull(cache.read(server, alice))
        assertNull(cache.read(server, bob))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `oversized snapshot is a cache miss and exact byte limit remains readable`() = runBlocking {
        val cache = HomeCache(dir, maxFileBytes = 256)
        val target = File(dir, "server_alice.json")
        cache.write(server, alice, HomeState(rowOrder = listOf("alice")))
        cache.write(server, bob, HomeState(rowOrder = listOf("bob")))
        val valid = target.readText()
        val exact = valid.padEnd(256, ' ')
        target.writeText(exact)
        assertEquals(256L, target.length())
        assertEquals(listOf("alice"), assertNotNull(cache.read(server, alice)).rowOrder)
        target.appendText(" ")
        assertNull(cache.read(server, alice))
        assertEquals(257L, target.length())
        assertEquals(listOf("bob"), assertNotNull(cache.read(server, bob)).rowOrder)
    }

    @Test
    fun `oversized UTF8 refresh retains previous complete snapshot`() = runBlocking {
        val cache = HomeCache(dir, maxFileBytes = 256)
        cache.write(server, alice, HomeState(rowOrder = listOf("previous")))
        val target = File(dir, "server_alice.json")
        val previous = target.readBytes()
        cache.write(server, alice, HomeState(rowOrder = listOf("ğ".repeat(120))))
        assertTrue(previous.contentEquals(target.readBytes()))
        assertEquals(listOf("previous"), assertNotNull(cache.read(server, alice)).rowOrder)
        assertEquals(listOf(target.name), dir.list()!!.toList())
        cache.write(server, alice, HomeState(rowOrder = listOf("next")))
        assertEquals(listOf("next"), assertNotNull(cache.read(server, alice)).rowOrder)
    }

    @Test
    fun `invalid UTF8 and linked snapshot are rejected without reading foreign data`() = runBlocking {
        val cache = HomeCache(dir, maxFileBytes = 256)
        val target = File(dir, "server_alice.json")
        cache.write(server, alice, HomeState(rowOrder = listOf("valid")))
        val valid = target.readBytes()
        target.writeBytes(valid + byteArrayOf(0xC3.toByte()))
        assertNull(cache.read(server, alice))
        val outside = File(dir, "other-file").apply { writeBytes(valid) }
        assertTrue(target.delete())
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        assertNull(cache.read(server, alice))
        assertTrue(valid.contentEquals(outside.readBytes()))
    }

    @Test
    fun `failed replacement removes its temporary file and allows a subsequent write`() = runBlocking {
        val cache = HomeCache(dir)
        val target = File(dir, "server_alice.json")
        assertTrue(target.mkdir())
        File(target, "blocker").writeText("preserve")
        cache.write(server, alice, HomeState(rowOrder = listOf("not-published")))
        assertEquals(listOf(target.name), dir.list()!!.toList())
        assertEquals("preserve", File(target, "blocker").readText())
        assertTrue(target.deleteRecursively())
        cache.write(server, alice, HomeState(rowOrder = listOf("published")))
        assertEquals(listOf("published"), assertNotNull(cache.read(server, alice)).rowOrder)
        assertEquals(listOf(target.name), dir.list()!!.toList())
    }
}
