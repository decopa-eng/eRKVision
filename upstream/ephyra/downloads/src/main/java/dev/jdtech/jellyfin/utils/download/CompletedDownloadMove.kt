package dev.jdtech.jellyfin.utils.download

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** A recovered rename requires a genuinely absent partial and a readable nonempty regular final
 * file, not a symbolic link. This is a point-in-time check in the app-owned download directory.
 */
internal fun recoveredCompletedDownload(partial: File, final: File): Boolean = try {
    val from = partial.toPath().toAbsolutePath().normalize()
    val to = final.toPath().toAbsolutePath().normalize()
    from != to && from.parent == to.parent &&
        Files.notExists(from, NOFOLLOW_LINKS) &&
        Files.isRegularFile(to, NOFOLLOW_LINKS) && Files.isReadable(to) && Files.size(to) > 0L
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

/**
 * Finalization and rollback change only the suffix within one directory. Never copy directly
 * into a final name or replace a pre-existing destination: either operation can damage the
 * only complete copy on failure. Leave the source for the existing retry/recovery path.
 */
internal fun moveCompletedDownload(source: File, target: File): Boolean = try {
    val from = source.toPath().toAbsolutePath().normalize()
    val to = target.toPath().toAbsolutePath().normalize()
    if (from == to || from.parent != to.parent ||
        !Files.isRegularFile(from, NOFOLLOW_LINKS) || !Files.isReadable(from) ||
        Files.size(from) <= 0L || Files.exists(to, NOFOLLOW_LINKS)
    ) {
        false
    } else {
        // No REPLACE_EXISTING. Both names are in the same directory and filesystem.
        Files.move(from, to)
        true
    }
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
