package dev.jdtech.jellyfin.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.di.DownloadHttpClient
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

@HiltWorker
class ImagesDownloaderWorker
@AssistedInject
constructor(
    @Assisted private val appContext: Context,
    @Assisted private val params: WorkerParameters,
    private val catalog: ItemCatalog,
    @DownloadHttpClient private val client: OkHttpClient,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val itemId = params.inputData.getString(KEY_ITEM_ID)!!.toItemId()
        return downloadImages(itemId = itemId)
    }

    private suspend fun downloadImages(itemId: ItemId): Result =
        withContext(Dispatchers.IO) {
            val item = catalog.getItem(itemId) ?: return@withContext Result.success()

            val uris =
                listOfNotNull(
                    item.images.primary?.let { "primary" to it },
                    item.images.backdrop?.let { "backdrop" to it },
                )
            if (uris.isEmpty()) return@withContext Result.success()

            val baseDir = try {
                artworkDirectory(appContext.filesDir, item.id.asString())
            } catch (e: IOException) {
                Timber.w(e, "Could not prepare downloaded artwork directory")
                return@withContext Result.retry()
            } ?: return@withContext Result.failure()

            var transientFailure = false
            for ((name, uri) in uris) {
                val file = File(baseDir, name)
                if (cachedArtwork(file)) continue
                // An occupied special or linked leaf is not a cache miss to overwrite.
                if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue

                try {
                    if (fetchArtwork(client, file, uri) == ArtworkTransfer.RETRY) {
                        transientFailure = true
                    }
                } catch (e: IOException) {
                    Timber.w(e, "Artwork transfer failed")
                    transientFailure = true
                } catch (_: IllegalArgumentException) {
                    Timber.w("Invalid artwork request")
                }
            }

            if (transientFailure) Result.retry() else Result.success()
        }

    companion object {
        const val KEY_ITEM_ID = "KEY_ITEM_ID"
    }
}

internal enum class ArtworkTransfer { COMPLETE, RETRY, SKIP }

/** We never request a range for artwork. A 206 (or other non-200 2xx) is not a full image. */
internal fun fetchArtwork(client: OkHttpClient, file: File, url: String): ArtworkTransfer {
    if (cachedArtwork(file)) return ArtworkTransfer.COMPLETE
    if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
        !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return ArtworkTransfer.SKIP
    val request = Request.Builder().url(url).build()
    return client.newCall(request).execute().use { response ->
        when {
            response.code == 200 -> {
                if (publishArtwork(file, response.body.byteStream(), response.body.contentLength()))
                    ArtworkTransfer.COMPLETE
                else ArtworkTransfer.RETRY
            }
            response.code == 408 || response.code in 500..599 -> ArtworkTransfer.RETRY
            else -> ArtworkTransfer.SKIP
        }
    }
}

/** Only a single opaque item segment beneath the app-private image root is accepted. */
internal fun artworkDirectory(filesDir: File, item: String): File? {
    if (item.isEmpty() || item == "." || item == ".." || '/' in item || '\\' in item || '\u0000' in item) return null
    val base = File(filesDir, "images")
    val dir = File(base, item)
    for (component in listOf(base, dir)) {
        if (Files.notExists(component.toPath(), NOFOLLOW_LINKS) && !component.mkdir()) {
            if (Files.notExists(component.toPath(), NOFOLLOW_LINKS)) throw IOException("Artwork directory unavailable")
        }
        if (!Files.isDirectory(component.toPath(), NOFOLLOW_LINKS)) return null
    }
    return dir
}

internal fun cachedArtwork(file: File): Boolean =
    Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() > 0L

/** Stream into a sibling staging file; only a complete nonempty body is published.
 * Static path validation, not a race-proof guarantee against concurrent directory replacement.
 */
internal fun publishArtwork(file: File, input: InputStream, expectedBytes: Long): Boolean {
    val parent = file.parentFile ?: return false
    if (!Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)) return false
    if (cachedArtwork(file)) return true
    if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
        !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return false
    val temp = File.createTempFile(".artwork-", ".tmp", parent)
    try {
        var count = 0L
        temp.outputStream().use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read <= 0 || read.toLong() > Long.MAX_VALUE - count ||
                    (expectedBytes >= 0L && read.toLong() > expectedBytes - count)) return false
                output.write(buffer, 0, read)
                count += read
            }
        }
        if (count <= 0L || (expectedBytes >= 0L && count != expectedBytes)) return false
        if (cachedArtwork(file)) return true
        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
            !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return false
        return temp.renameTo(file)
    } finally {
        temp.delete()
    }
}
