package dev.jdtech.jellyfin.metadata.tmdb

import java.io.InputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/**
 * Disposable, device-local artwork bytes only. Use a dedicated private cache directory,
 * a single instance in the ordinary app process, and an I/O dispatcher.
 * No API tokens, local media paths, user queries or profile bindings are stored.
 * This is not an image decoder or network fetcher. Callers must respect response caching
 * policy, decode with resource limits, and never use the cache as proof of identity.
 */
class TmdbArtworkCache(
    private val root: File,
    private val nowMillis: () -> Long,
    private val maxTotalBytes: Long = 64L * 1024 * 1024,
    internal val maxImageBytes: Int = 4 * 1024 * 1024,
    private val maxEntries: Int = 128,
    internal val ttlMillis: Long = 24L * 60 * 60 * 1000,
) {
    init {
        require(maxImageBytes in 1..4 * 1024 * 1024)
        require(maxTotalBytes in maxImageBytes.toLong()..64L * 1024 * 1024)
        require(maxEntries in 1..128 && ttlMillis in 1..24L * 60 * 60 * 1000)
    }

    private val lock = Any()
    private val namePattern = Regex("[0-9a-f]{64}\\.art")
    private val pendingPattern = Regex("\\.art-[0-9]{1,20}\\.pending")
    private val urlPattern = Regex("https://image\\.tmdb\\.org/t/p/w[0-9]{2,4}/[A-Za-z0-9_-]{1,150}\\.(jpg|jpeg|png|webp)")

    internal fun requireUrl(url: String) {
        require(urlPattern.matches(url)) { "Invalid TMDB artwork URL" }
    }

    private fun file(url: String): File {
        requireUrl(url)
        val digest = MessageDigest.getInstance("SHA-256").digest(url.encodeToByteArray())
        // Preserve the exact lowercase SHA-256 filename without 32 Formatter calls.
        val key = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val value = digest[i].toInt() and 255
            key[i * 2] = hex[value ushr 4]
            key[i * 2 + 1] = hex[value and 15]
        }
        return File(root, key.concatToString() + ".art")
    }

    private fun initialize() {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) Files.createDirectories(root.toPath())
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) { "Invalid artwork cache directory" }
    }

    // Only owned cache files may be deleted. Unknown contents fail closed.
    private fun inventory(): List<File> {
        initialize()
        val owned = ArrayList<File>()
        val abandoned = ArrayList<java.nio.file.Path>()
        Files.newDirectoryStream(root.toPath()).use { entries ->
            for (entry in entries) {
                check(owned.size + abandoned.size < 256 &&
                    Files.isRegularFile(entry, NOFOLLOW_LINKS)) { "Unexpected artwork cache entry" }
                val name = entry.fileName.toString()
                when {
                    namePattern.matches(name) -> owned.add(entry.toFile())
                    pendingPattern.matches(name) -> abandoned.add(entry)
                    else -> error("Unexpected artwork cache entry")
                }
            }
        }
        // Validate the whole inventory before removing any abandoned atomic write.
        abandoned.forEach { Files.delete(it) }
        return owned
    }

    private fun expired(file: File, now: Long): Boolean {
        val time = Files.getLastModifiedTime(file.toPath(), NOFOLLOW_LINKS).toMillis()
        return time < 0 || now < time || now - time > ttlMillis
    }

    // Minimal container signature check, not a full decoder/validation.
    internal fun imageSignature(url: String, bytes: ByteArray): Boolean {
        fun at(offset: Int, vararg values: Int) =
            offset + values.size <= bytes.size && values.indices.all {
                bytes[offset + it].toInt() and 255 == values[it]
            }
        return when (url.substringAfterLast('.')) {
            "jpg", "jpeg" -> at(0, 255, 216, 255)
            "png" -> at(0, 137, 80, 78, 71, 13, 10, 26, 10)
            "webp" -> at(0, 82, 73, 70, 70) && at(8, 87, 69, 66, 80)
            else -> false
        }
    }

    fun read(url: String): ByteArray? = synchronized(lock) {
        val target = file(url)
        val files = inventory()
        if (target !in files) return@synchronized null
        val length = target.length()
        if (expired(target, nowMillis()) || length !in 1L..maxImageBytes.toLong()) {
            Files.delete(target.toPath())
            return@synchronized null
        }
        // Allocate only the validated result size, not an expanding buffer and
        // its final copy. Refuse a short or growing file rather than publishing
        // bytes from a length that changed during the read.
        val bytes = Files.newInputStream(target.toPath(), NOFOLLOW_LINKS).use { input ->
            readExactArtwork(input, length.toInt(), maxImageBytes)
        } ?: return@synchronized null
        if (!imageSignature(url, bytes)) {
            Files.delete(target.toPath())
            return@synchronized null
        }
        bytes
    }

    /** Caller supplies bytes only after validating the HTTPS response and cache policy. */
    fun put(url: String, bytes: ByteArray): Unit = synchronized(lock) {
        val target = file(url)
        require(bytes.size in 1..maxImageBytes && imageSignature(url, bytes)) { "Invalid artwork bytes" }
        val now = nowMillis()
        require(now >= 0)
        val existing = inventory().filter { candidate ->
            if (expired(candidate, now) || candidate.length() !in 1L..maxImageBytes.toLong()) {
                Files.delete(candidate.toPath())
                false
            } else candidate != target
        }.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }).toMutableList()
        var total = existing.sumOf { it.length() }
        while (existing.size >= maxEntries || total + bytes.size > maxTotalBytes) {
            val oldest = existing.removeAt(0)
            total -= oldest.length()
            Files.delete(oldest.toPath())
        }
        val pending = Files.createTempFile(root.toPath(), ".art-", ".pending")
        try {
            FileOutputStream(pending.toFile()).use { it.write(bytes); it.fd.sync() }
            Files.setLastModifiedTime(pending, FileTime.fromMillis(now))
            Files.move(pending, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(pending) }
    }

    fun clear(): Unit = synchronized(lock) {
        inventory().forEach { Files.delete(it.toPath()) }
    }
}

/** One bounded allocation; neither a growing file nor a short read is a cache hit. */
internal fun readExactArtwork(input: InputStream, length: Int, limit: Int): ByteArray? {
    if (length !in 1..limit) return null
    val bytes = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val count = input.read(bytes, offset, length - offset)
        if (count <= 0 || count > length - offset) return null
        offset += count
    }
    return if (input.read() == -1) bytes else null
}
