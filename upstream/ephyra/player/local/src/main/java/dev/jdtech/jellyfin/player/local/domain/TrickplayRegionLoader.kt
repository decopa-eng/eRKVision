package dev.jdtech.jellyfin.player.local.domain

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.player.core.domain.models.TrickplayTileLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import timber.log.Timber

/** The width the TV player shows trickplay thumbnails at. */
const val TV_TRICKPLAY_WIDTH_DP = 240

/**
 * CE (#134): a trickplay loader for weak TV boxes. [TrickplayLoader] keeps whole decoded
 * sprite-sheets in memory (a 10x10 sheet of 320x180 thumbnails is about 23 MB as ARGB). This one
 * keeps only the compressed sheets and decodes one cell at a time with [BitmapRegionDecoder], in
 * RGB_565 and sub-sampled to [targetWidth]. A few recent thumbnails stay cached, so moving back and
 * forth over the same spot doesn't decode again.
 *
 * CE (#860): the sheets are those of [mediaSourceId], the version that plays (null: the item's
 * own), and a sheet that fails is not asked for again for [TrickplaySheetFailures.RETRY_AFTER_MS].
 */
class TrickplayRegionLoader(
    private val media: PlaybackMedia,
    private val itemId: ItemId,
    private val mediaSourceId: MediaSourceId?,
    private val tiles: TrickplayTiles,
    /** The width the thumbnail is shown at, in pixels. Decoding stops at the power of two above. */
    targetWidth: Int,
    /** A monotonic clock in milliseconds, for how long a failed sheet is left alone. */
    nowMs: () -> Long = SystemClock::elapsedRealtime,
) : TrickplayTileLoader {

    private val sampleSize = TrickplayTiles.sampleSize(tiles.width, targetWidth)

    private val failures = TrickplaySheetFailures(nowMs)

    // One lock for fetching and decoding: decoders aren't shared between threads, and an evicted
    // decoder can be recycled without racing a decode. Seeking asks for one thumbnail at a time,
    // so serial work costs nothing.
    private val lock = Mutex()
    private val lifecycleLock = Any()
    @Volatile private var released = false

    // Serialize native decoder use. Pair the final closed-state check with unlocking,
    // so release cannot miss the last owner between its check and unlock.
    private suspend fun <T> whileOpen(block: suspend () -> T?): T? {
        if (released) return null
        lock.lock()
        try {
            return if (released) null else block()
        } finally {
            synchronized(lifecycleLock) {
                try {
                    if (released) decoders.evictAll()
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    internal fun retainedDecoderCount(): Int = decoders.size()
    internal fun retainedThumbnailCount(): Int = thumbnails.size()

    private val decoders =
        object : LruCache<Int, BitmapRegionDecoder>(DECODER_CACHE_SIZE) {
            override fun entryRemoved(
                evicted: Boolean,
                key: Int,
                oldValue: BitmapRegionDecoder,
                newValue: BitmapRegionDecoder?,
            ) {
                // Only called from inside [lock] (put and evictAll), so no decode is running.
                oldValue.recycle()
            }
        }

    // Cropped thumbnails, keyed by thumbnail index. Bitmaps handed out are never recycled: the UI
    // may still draw one after it leaves the cache, so the GC reclaims them.
    private val thumbnails = LruCache<Int, Bitmap>(THUMBNAIL_CACHE_SIZE)

    private val options =
        BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }

    override suspend fun tileAt(positionMs: Long): Bitmap? {
        if (released) return null
        val location = tiles.locate(positionMs) ?: return null
        synchronized(lifecycleLock) {
            if (released) return null
            thumbnails.get(location.index)?.let { return it }
        }
        return whileOpen {
            thumbnails.get(location.index)?.let {
                return@whileOpen it
            }
            val decoder = decoderFor(location.sheetIndex) ?: return@whileOpen null
            withContext(Dispatchers.Default) {
                    val rect =
                        Rect(
                            location.offsetX,
                            location.offsetY,
                            location.offsetX + tiles.width,
                            location.offsetY + tiles.height,
                        )
                    if (rect.right > decoder.width || rect.bottom > decoder.height) {
                        Timber.w(
                            "Trickplay tile out of bounds: sheet=${location.sheetIndex} " +
                                "tile=${location.index} rect=$rect " +
                                "sheet=${decoder.width}x${decoder.height}",
                        )
                        return@withContext null
                    }
                    try {
                        decoder.decodeRegion(rect, options)
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to decode trickplay tile ${location.index}")
                        null
                    } catch (e: OutOfMemoryError) {
                        Timber.e(e, "No memory for trickplay tile ${location.index}")
                        null
                    }
                }
                ?.let { tile ->
                    synchronized(lifecycleLock) {
                        if (released) null else {
                            thumbnails.put(location.index, tile)
                            tile
                        }
                    }
                }
        }
    }

    /** Fetches the sheet for [positionMs] ahead of time, so the first thumbnail shows quickly. */
    suspend fun prefetch(positionMs: Long) {
        val location = tiles.locate(positionMs) ?: return
        whileOpen { decoderFor(location.sheetIndex) }
    }

    private suspend fun decoderFor(sheetIndex: Int): BitmapRegionDecoder? {
        if (released) return null
        decoders.get(sheetIndex)?.let {
            return it
        }
        if (sheetIndex < 0 || sheetIndex >= tiles.sheetCount) return null
        // A sheet that failed a moment ago would fail again: every seek step asked anew (#860).
        if (!failures.mayTry(sheetIndex)) return null
        // A dispatcher return may be cancelled after native allocation. Keep ownership
        // in this coroutine until the cache takes it, so that path also recycles it.
        var unowned: BitmapRegionDecoder? = null
        try {
            withContext(Dispatchers.IO) {
                try {
                    val bytes =
                        media.getTrickplayData(itemId, tiles.width, sheetIndex, mediaSourceId)
                            ?: return@withContext
                    currentCoroutineContext().ensureActive()
                    if (!released) unowned = newDecoder(bytes)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Failed to load trickplay sheet $sheetIndex")
                } catch (e: OutOfMemoryError) {
                    Timber.e(e, "No memory for trickplay sheet $sheetIndex")
                }
            }
            currentCoroutineContext().ensureActive()
            if (released) return null
            val decoder = unowned
            if (decoder == null) {
                failures.failed(sheetIndex)
                return null
            }
            failures.loaded(sheetIndex)
            decoders.put(sheetIndex, decoder)
            unowned = null
            return decoder
        } finally {
            unowned?.recycle()
        }
    }

    override fun release() {
        synchronized(lifecycleLock) {
            released = true
            thumbnails.evictAll()
            // Never wait for native decode or HTTP on the main thread. If busy,
            // whileOpen's finalizer recycles decoders before releasing ownership.
            if (lock.tryLock()) {
                try {
                    decoders.evictAll()
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    private companion object {
        const val DECODER_CACHE_SIZE = 2
        const val THUMBNAIL_CACHE_SIZE = 12

        fun newDecoder(bytes: ByteArray): BitmapRegionDecoder? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            }
    }
}
