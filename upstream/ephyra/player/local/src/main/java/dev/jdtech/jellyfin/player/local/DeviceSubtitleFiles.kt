package dev.jdtech.jellyfin.player.local

import android.app.Application
import android.provider.OpenableColumns
import androidx.core.net.toUri
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleCopy
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleSessionCache
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * CE (#853): subtitle files the user picks on the device, copied to the app's cache so that both
 * engines open them as a plain path. The player's view model takes this instead of a `Context`.
 */
interface DeviceSubtitleFiles {
    /** Reads the document at [uri] (a content URI from the system picker) and copies it. */
    suspend fun copy(uri: String, preferTurkishLegacy: Boolean = false): DeviceSubtitleCopy

    /** Retires this player's session and removes only its own copies off the calling thread. */
    fun close()
}

/** [DeviceSubtitleFiles] over the application's content resolver and cache folder. */
class AndroidDeviceSubtitleFiles(
    private val application: Application,
    private val io: CoroutineDispatcher,
    /** Outlives the player, so a delete from a closing player still runs. */
    private val scope: CoroutineScope,
) : DeviceSubtitleFiles {
    private val cache = DeviceSubtitleSessionCache(File(application.cacheDir, DEVICE_SUBTITLES_FOLDER))

    override suspend fun copy(uri: String, preferTurkishLegacy: Boolean): DeviceSubtitleCopy =
        withContext(io) {
            val documentUri = uri.toUri()
            // A document id names its folder too ("primary:Download/x.srt"): only "x.srt".
            val name =
                displayName(uri)
                    ?: documentUri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                    ?: "subtitle"
            cache.copy(name, preferTurkishLegacy) {
                application.contentResolver.openInputStream(documentUri)
                    ?: throw FileNotFoundException("No stream for $uri")
            }
        }

    override fun close() {
        cache.retire()
        scope.launch(io) { cache.cleanRetired() }
    }

    /** The name the document's provider gives it, or null when it gives none. */
    private fun displayName(uri: String): String? =
        try {
            application.contentResolver
                .query(uri.toUri(), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }
                    else null
                }
        } catch (e: Exception) {
            // A provider that refuses the query can still give the stream.
            Timber.w(e, "No display name for a subtitle file from the device")
            null
        }

    private companion object {
        const val DEVICE_SUBTITLES_FOLDER = "device-subtitles"
    }
}
