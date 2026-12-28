package dev.jdtech.jellyfin.player.local.engine.mpv

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MpvSubtitleCacheTest {
    @TempDir lateinit var root: File

    @Test
    fun `active cache writes exact bytes and retirement removes only its own directory`() {
        val directory = File(root, "owner")
        val other = File(root, "other").apply { mkdirs() }
        val keep = File(other, "keep.srt").apply { writeText("keep") }
        val target = File(directory, "0-test.srt")
        val bytes = byteArrayOf(1, 2, 3)
        val cache = MpvSubtitleCache(directory)

        cache.write(target, ByteArrayInputStream(bytes))
        assertContentEquals(bytes, target.readBytes())
        cache.cleanRetired()
        assertTrue(target.isFile, "active cleanup does nothing")
        cache.retire()
        cache.cleanRetired()

        assertFalse(directory.exists())
        assertTrue(keep.isFile)
        assertFailsWith<InterruptedIOException> { cache.write(target, ByteArrayInputStream(bytes)) }
        assertFalse(directory.exists(), "late callback must not recreate directory")
    }

    @Test
    fun `retirement during a blocked write prevents publication and cleans after it exits`() {
        val directory = File(root, "owner")
        val cache = MpvSubtitleCache(directory)
        val target = File(directory, "0-test.srt")
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        val input = object : InputStream() {
            override fun read(): Int = error("bulk reads only")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                bytes[offset] = 1
                return 1
            }
        }
        try {
            val writing = pool.submit {
                assertFailsWith<InterruptedIOException> { cache.write(target, input) }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Prove retirement is not blocked by an active IO callback.
            pool.submit { cache.retire() }.get(5, TimeUnit.SECONDS)
            val cleaning = pool.submit { cache.cleanRetired() }
            resume.countDown()
            writing.get(5, TimeUnit.SECONDS)
            cleaning.get(5, TimeUnit.SECONDS)
            assertFalse(directory.exists())
            assertFailsWith<InterruptedIOException> {
                cache.write(target, ByteArrayInputStream(byteArrayOf(2)))
            }
            assertFalse(directory.exists())
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }
}
