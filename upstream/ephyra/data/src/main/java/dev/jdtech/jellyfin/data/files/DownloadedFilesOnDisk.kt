package dev.jdtech.jellyfin.data.files

import android.content.Context
import dev.jdtech.jellyfin.application.downloads.port.DownloadedFiles
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.asString
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * #966: [DownloadedFiles] in the app's files directory, where the downloader and
 * `ImagesDownloaderWorker` write them: `images/<item>/<image>` and `trickplay/<item>/<version>/
 * <index>`. Moved out of the repository, which read them with its own `Context`. The directory is
 * looked up on each read, as the repository did.
 */
class DownloadedFilesOnDisk(private val context: Context) : DownloadedFiles {
    override fun hasImage(itemId: ItemId, image: String): Boolean {
        val item = itemId.asString()
        if (!safeSegment(item) || !safeSegment(image)) return false
        return try {
            val base = File(context.filesDir, "images")
            val dir = File(base, item)
            val file = File(dir, image)
            Files.isDirectory(base.toPath(), NOFOLLOW_LINKS) &&
                Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() > 0L
        } catch (_: SecurityException) {
            false
        }
    }

    override fun trickplaySheet(
        itemId: ItemId,
        mediaSourceId: MediaSourceId?,
        index: Int,
    ): ByteArray? {
        // Preserve version selection, but never read through an opaque ID or a static link.
        val item = itemId.asString()
        val version = mediaSourceId?.asString()
        if (index < 0 || !safeSegment(item) || (version != null && !safeSegment(version))) return null
        return try {
            val base = File(context.filesDir, "trickplay")
            val itemDir = File(base, item)
            if (!Files.isDirectory(base.toPath(), NOFOLLOW_LINKS) ||
                !Files.isDirectory(itemDir.toPath(), NOFOLLOW_LINKS)) return null
            val source =
                if (version != null) File(itemDir, version)
                else itemDir.listFiles()?.firstOrNull { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                    ?: return null
            if (!Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) return null
            val sheet = File(source, index.toString())
            if (!Files.isRegularFile(sheet.toPath(), NOFOLLOW_LINKS)) return null
            sheet.readBytes()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun safeSegment(value: String): Boolean =
        value.isNotEmpty() && value != "." && value != ".." && '/' !in value && '\\' !in value && '\u0000' !in value
}
