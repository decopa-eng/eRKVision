package dev.jdtech.jellyfin.player.local.domain

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class DeviceSubtitleSessionCacheTest {
    private val root = Files.createTempDirectory("subtitle-sessions").toFile()
    private val bytes = "1\n00:00:01,000 --> 00:00:02,000\nİstanbul\n".toByteArray(Charsets.UTF_8)

    @AfterEach
    fun cleanup() { root.deleteRecursively() }

    private fun copy(cache: DeviceSubtitleSessionCache) =
        assertIs<DeviceSubtitleCopy.Copied>(cache.copy("same.srt") { ByteArrayInputStream(bytes) }).subtitle

    @Test
    fun `same content in two sessions has separate lifetimes`() {
        val first = DeviceSubtitleSessionCache(root)
        val second = DeviceSubtitleSessionCache(root)
        val a = copy(first)
        val b = copy(second)
        assertEquals(a.hash, b.hash)
        assertNotEquals(a.path, b.path)
        assertEquals(a.path, copy(first).path)
        first.retire()
        first.cleanRetired()
        first.cleanRetired()
        assertFalse(File(a.path).exists())
        assertTrue(File(b.path).readBytes().contentEquals(bytes))
        assertEquals(b.path, copy(second).path)
        assertIs<DeviceSubtitleCopy.Failed>(first.copy("same.srt") { error("retired opener called") })
        second.retire()
        second.cleanRetired()
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test
    fun `retirement during blocked import cannot publish or recreate cache after cleanup`() {
        val cache = DeviceSubtitleSessionCache(root)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val work = pool.submit<DeviceSubtitleCopy> {
                cache.copy("same.srt") {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    ByteArrayInputStream(bytes)
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cache.retire()
            val cleanup = pool.submit { cache.cleanRetired() }
            resume.countDown()
            assertEquals(DeviceSubtitleCopy.Failed(DeviceSubtitleFailure.UNREADABLE),
                work.get(10, TimeUnit.SECONDS))
            cleanup.get(10, TimeUnit.SECONDS)
            assertTrue(root.listFiles().isNullOrEmpty())
            assertIs<DeviceSubtitleCopy.Failed>(cache.copy("same.srt") { error("retired opener called") })
            assertTrue(root.listFiles().isNullOrEmpty())
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `explicit Turkish decoding travels through the session cache without replacing normal copy`() {
        val cache = DeviceSubtitleSessionCache(root)
        val text = "1\n00:00:01,000 --> 00:00:02,000\nİstanbul ışık ŞĞÜÖÇ\n"
        val legacy = text.toByteArray(charset("windows-1254"))
        val original = assertIs<DeviceSubtitleCopy.Copied>(cache.copy("old.srt") { ByteArrayInputStream(legacy) }).subtitle
        val turkish = assertIs<DeviceSubtitleCopy.Copied>(cache.copy("old.srt", true) { ByteArrayInputStream(legacy) }).subtitle
        assertNotEquals(original.path, turkish.path)
        assertNotEquals(text, File(original.path).readText())
        assertEquals(text, File(turkish.path).readText())
        val unicode = assertIs<DeviceSubtitleCopy.Copied>(cache.copy("utf8.srt", true) { ByteArrayInputStream(text.toByteArray()) }).subtitle
        assertEquals(text, File(unicode.path).readText())
        cache.retire()
        cache.cleanRetired()
        assertTrue(root.listFiles().isNullOrEmpty())
    }
}
