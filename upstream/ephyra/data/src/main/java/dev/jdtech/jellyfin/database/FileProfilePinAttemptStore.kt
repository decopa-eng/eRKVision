package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.port.ProfilePinAttemptStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One app-scoped instance in noBackupFilesDir, separate from portable profile
 * data. Fixed-size per-profile records, no credential material or wall-clock data.
 * A process restart preserves the count; the service re-arms the cooldown.
 */
class FileProfilePinAttemptStore(
    directory: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ProfilePinAttemptStore {
    private val root = directory.absoluteFile.toPath()
    private val lock = Any()

    private fun path(profileId: String): Path {
        require(profileId.isNotBlank())
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(profileId.encodeToByteArray(throwOnInvalidSequence = true))
            .joinToString("") { "%02x".format(it) }
        return root.resolve(digest + ".count")
    }

    private fun checkedRoot(create: Boolean): Boolean {
        if (create) Files.createDirectories(root)
        val attrs = try {
            Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        }
        check(attrs.isDirectory) { "Invalid PIN budget directory" }
        return true
    }

    private fun load(target: Path): Int {
        if (!checkedRoot(false)) return 0
        val attrs = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return 0
        }
        check(attrs.isRegularFile && attrs.size() == 1L) { "Invalid PIN budget record" }
        return Files.newInputStream(target, NOFOLLOW_LINKS).use {
            val value = it.read()
            check(value in 1..5 && it.read() == -1) { "Invalid PIN budget value" }
            value
        }
    }

    override suspend fun read(profileId: String): Int = withContext(io) {
        synchronized(lock) { load(path(profileId)) }
    }

    override suspend fun write(profileId: String, count: Int): Unit = withContext(io) {
        require(count in 0..5)
        synchronized(lock) {
            val target = path(profileId)
            val before = load(target)
            if (before != count) {
                if (count == 0) {
                    Files.delete(target)
                } else {
                    check(checkedRoot(true))
                    val pending = Files.createTempFile(root, ".pin-", ".pending")
                    try {
                        FileOutputStream(pending.toFile()).use {
                            it.write(count)
                            it.fd.sync()
                        }
                        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(pending)
                    }
                }
            }
        }
    }
}
