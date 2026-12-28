package dev.jdtech.jellyfin.player.local.engine.mpv

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Owns the lifetime of one player's downloaded subtitle directory. Retirement never waits
 * on the main thread. The IO cleanup waits for existing writers, and late callbacks cannot
 * recreate the retired directory. Separate downloads may still write concurrently.
 */
internal class MpvSubtitleCache(private val directory: File) {
    private val retired = AtomicBoolean(false)
    private val lifetime = ReentrantReadWriteLock()

    @Throws(IOException::class)
    fun write(target: File, input: InputStream) = lifetime.read {
        if (retired.get()) throw InterruptedIOException("Subtitle cache retired")
        try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                throw IOException("Cannot create subtitle cache")
            }
            target.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    if (retired.get()) throw InterruptedIOException("Subtitle cache retired")
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (count !in 1..buffer.size) throw IOException("Invalid subtitle stream read count")
                    output.write(buffer, 0, count)
                }
            }
            if (retired.get()) throw InterruptedIOException("Subtitle cache retired")
        } catch (error: IOException) {
            target.delete()
            throw error
        }
    }

    fun retire() {
        retired.set(true)
    }

    fun cleanRetired() = lifetime.write {
        if (retired.get()) directory.deleteRecursively()
    }
}
