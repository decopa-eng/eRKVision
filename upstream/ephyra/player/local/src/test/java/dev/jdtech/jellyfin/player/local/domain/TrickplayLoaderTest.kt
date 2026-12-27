package dev.jdtech.jellyfin.player.local.domain

import android.graphics.Bitmap
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.testing.fakeRole
import dev.jdtech.jellyfin.testing.kotlinName
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * #860: the trickplay loaders ask for the sheets of the version that plays, leave a sheet that
 * failed alone for a while instead of asking again on every scrub frame, and do not crash the
 * player on a sheet too large to decode whole.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrickplayLoaderTest {

    private val itemId = "0f8fad5b-d9cb-469f-a165-70867728950e".toItemId()
    private val version = "b4ad6ac4d1d0ce1a1e2d5d4e3c2b1a09".toMediaSourceId()

    @Volatile private var now = 0L

    /** How often the loader read the clock; it reads it when it records or checks a failure. */
    private val clockReads = AtomicInteger()

    private fun awaitClockRead() {
        val deadline = System.currentTimeMillis() + 5_000
        while (clockReads.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, clockReads.get(), "the neighbour's failure was not recorded")
    }

    private class Request(val width: Int, val index: Int, val mediaSourceId: MediaSourceId?)

    private class FakeRepository {
        val requests = mutableListOf<Request>()

        /** What a request for a sheet index answers: bytes, null, or a throwable to throw. */
        var answerFor: (index: Int) -> ByteArray? = { null }

        /** The same answer for every sheet. */
        var answer: () -> ByteArray?
            get() = { answerFor(0) }
            set(value) {
                answerFor = { value() }
            }

        private val unused =
            fakeRole<PlaybackMedia> { _, method, _ ->
                error("Unexpected call to ${method.kotlinName}")
            }

        val repository: PlaybackMedia =
            object : PlaybackMedia by unused {
                override suspend fun getTrickplayData(
                    itemId: ItemId,
                    width: Int,
                    index: Int,
                    mediaSourceId: MediaSourceId?,
                ): ByteArray? {
                    synchronized(requests) { requests += Request(width, index, mediaSourceId) }
                    return answerFor(index)
                }
            }

        fun count() = synchronized(requests) { requests.size }

        /** Waits until [n] requests were made; the neighbours are fetched in the background. */
        fun awaitCount(n: Int) {
            val deadline = System.currentTimeMillis() + 5_000
            while (count() < n && System.currentTimeMillis() < deadline) Thread.sleep(10)
        }
    }

    private val fake = FakeRepository()

    /** One sheet of [columns] x [rows] thumbnails of [width] x [height], as a JPEG. */
    private fun sheet(width: Int, height: Int, columns: Int, rows: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width * columns, height * rows, Bitmap.Config.RGB_565)
        return ByteArrayOutputStream()
            .also { bitmap.compress(Bitmap.CompressFormat.JPEG, 50, it) }
            .toByteArray()
            .also { bitmap.recycle() }
    }

    private fun loader(
        width: Int = 320,
        height: Int = 180,
        columns: Int = 10,
        rows: Int = 10,
        // One sheet by default: no neighbours to fetch ahead.
        thumbnailCount: Int = columns * rows,
        maxSheetPixels: Long = TrickplayLoader.MAX_SHEET_PIXELS,
        maxCacheBytes: Long = 48L * 1024 * 1024,
        cropTile: (Bitmap, Int, Int, Int, Int) -> Bitmap = { sheet, x, y, w, h ->
            Bitmap.createBitmap(sheet, x, y, w, h)
        },
    ) =
        TrickplayLoader(
            media = fake.repository,
            itemId = itemId,
            mediaSourceId = version,
            width = width,
            height = height,
            tileWidth = columns,
            tileHeight = rows,
            thumbnailCount = thumbnailCount,
            interval = 10_000,
            nowMs = {
                // Read first, then signal, so the test cannot move the clock in between.
                val current = now
                clockReads.incrementAndGet()
                current
            },
            maxSheetPixels = maxSheetPixels,
            maxCacheBytes = maxCacheBytes,
            cropTile = cropTile,
        )

    @Test
    fun `the sheet is asked for the version that plays`() = runBlocking {
        fake.answer = { sheet(320, 180, 10, 10) }
        val loader = loader()

        assertNotNull(loader.tileAt(0))

        val request = fake.requests.single()
        assertEquals(version, request.mediaSourceId)
        assertEquals(320, request.width)
        assertEquals(0, request.index)
    }

    @Test
    fun `a sheet that failed is not asked for again within the window`() = runBlocking {
        val loader = loader()

        assertNull(loader.tileAt(0))
        assertNull(loader.tileAt(5_000))
        assertNull(loader.tileAt(20_000))
        now = TrickplaySheetFailures.RETRY_AFTER_MS - 1
        assertNull(loader.tileAt(30_000))

        assertEquals(1, fake.count())
    }

    @Test
    fun `a sheet that failed is asked for again after the window, and then shows`() = runBlocking {
        val loader = loader()
        assertNull(loader.tileAt(0))

        fake.answer = { sheet(320, 180, 10, 10) }
        now = TrickplaySheetFailures.RETRY_AFTER_MS
        assertNotNull(loader.tileAt(0))
        assertNotNull(loader.tileAt(10_000))

        assertEquals(2, fake.count())
    }

    @Test
    fun `a failed request counts as a failure too`() = runBlocking {
        fake.answer = { throw IOException("timeout") }
        val loader = loader()

        assertNull(loader.tileAt(0))
        assertNull(loader.tileAt(0))

        assertEquals(1, fake.count())
    }

    @Test
    fun `running out of memory on a sheet costs the preview, not the player`() = runBlocking {
        fake.answer = { throw OutOfMemoryError("sheet") }
        val loader = loader()

        assertNull(loader.tileAt(0))
        assertNull(loader.tileAt(0))

        assertEquals(1, fake.count())
    }

    @Test
    fun `a sheet clearly over the limit is decoded sampled down`() = runBlocking {
        // 4x4 thumbnails of 1600x900: 6400x3600, 1.25 times the limit, so decoded at half size.
        fake.answer = { sheet(1600, 900, 4, 4) }
        val loader = loader(width = 1600, height = 900, columns = 4, rows = 4)

        val first = assertNotNull(loader.tileAt(0))
        assertEquals(800, first.width)
        assertEquals(450, first.height)
        // The last cell, at the far corner of the sheet, is still inside the sampled sheet.
        val last = assertNotNull(loader.tileAt(15 * 10_000L))
        assertEquals(800, last.width)
    }

    @Test
    fun `a 16 by 9 sheet at the default width is decoded at full size`() = runBlocking {
        fake.answer = { sheet(320, 180, 10, 10) }

        val tile = assertNotNull(loader().tileAt(0))

        assertEquals(320, tile.width)
        assertEquals(180, tile.height)
    }

    @Test
    fun `a 4 by 3 sheet at the default width is decoded at full size`() = runBlocking {
        // 10x10 thumbnails of 320x240: 3200x2400, taller than the 16:9 default sheet.
        fake.answer = { sheet(320, 240, 10, 10) }

        val tile = assertNotNull(loader(width = 320, height = 240).tileAt(99 * 10_000L))

        assertEquals(320, tile.width)
        assertEquals(240, tile.height)
    }

    @Test
    fun `a sampled sheet whose size is not a multiple of the sample still gives its last cell`() =
        runBlocking {
            // 3x3 thumbnails of 427x241: 1281x723, decoded at half size as 640 or 641 wide.
            fake.answer = { sheet(427, 241, 3, 3) }
            val loader =
                loader(width = 427, height = 241, columns = 3, rows = 3, maxSheetPixels = 300_000)

            val last = assertNotNull(loader.tileAt(8 * 10_000L))

            assertEquals(213, last.width)
            assertEquals(120, last.height)
        }

    @Test
    fun `the sample size is the power of two that brings a sheet within the limit`() {
        assertEquals(1, TrickplayLoader.sheetSampleSize(3200, 1800))
        assertEquals(1, TrickplayLoader.sheetSampleSize(3200, 2400))
        // Portrait 9:16 at 320 wide: 320x569 tiles.
        assertEquals(1, TrickplayLoader.sheetSampleSize(3200, 5690))
        assertEquals(2, TrickplayLoader.sheetSampleSize(3201, 5760))
        assertEquals(2, TrickplayLoader.sheetSampleSize(6400, 3600))
        assertEquals(4, TrickplayLoader.sheetSampleSize(12800, 7200))
    }

    @Test
    fun `a failed neighbour is not fetched ahead again within the window`() = runBlocking {
        // Two sheets: 0 loads, 1 (the neighbour fetched ahead) fails.
        fake.answerFor = { index -> if (index == 0) sheet(320, 180, 10, 10) else null }
        val loader = loader(thumbnailCount = 200)

        assertNotNull(loader.tileAt(0))
        // Recording the neighbour's failure is the first read of the clock: wait for it, so the
        // window starts at 0 and not at a time the test sets below.
        awaitClockRead()
        assertEquals(listOf(0, 1), fake.requests.map { it.index })

        // Scrubbing on in sheet 0 does not fetch sheet 1 again: the prefetch decides at once.
        assertNotNull(loader.tileAt(10_000))
        assertNotNull(loader.tileAt(20_000))
        assertEquals(2, fake.count())

        // After the window it is fetched ahead again.
        now = TrickplaySheetFailures.RETRY_AFTER_MS
        assertNotNull(loader.tileAt(30_000))
        fake.awaitCount(3)
        assertEquals(listOf(0, 1, 1), fake.requests.map { it.index })
    }

    @Test
    fun `a cancelled load is not remembered as a failure`() = runBlocking {
        var first = true
        fake.answer = {
            if (first) {
                first = false
                throw CancellationException("load cancelled")
            }
            sheet(320, 180, 10, 10)
        }
        val loader = loader()

        assertNull(loader.tileAt(0))
        // Asked again at once, without waiting for the window.
        assertNotNull(loader.tileAt(0))

        assertEquals(2, fake.count())
    }

    @Test
    fun `running out of memory on a crop leaves the sheet alone for the window`() = runBlocking {
        fake.answer = { sheet(320, 180, 10, 10) }
        var crops = 0
        val loader =
            loader(
                cropTile = { sheet, x, y, w, h ->
                    crops++
                    if (crops == 1) throw OutOfMemoryError("crop")
                    Bitmap.createBitmap(sheet, x, y, w, h)
                },
            )

        assertNull(loader.tileAt(0))
        // Within the window: no new crop, no new request.
        assertNull(loader.tileAt(10_000))
        assertEquals(1, crops)
        assertEquals(1, fake.count())

        // After it: the sheet (dropped to free memory) is loaded again and shows.
        now = TrickplaySheetFailures.RETRY_AFTER_MS
        assertNotNull(loader.tileAt(10_000))
        assertEquals(2, crops)
        assertEquals(2, fake.count())
    }

    @Test
    fun `cache allocation budget follows heap and has a ceiling`() {
        assertEquals(16L * 1024 * 1024, TrickplayLoader.defaultCacheBytes(128L * 1024 * 1024))
        assertEquals(48L * 1024 * 1024, TrickplayLoader.defaultCacheBytes(1024L * 1024 * 1024))
    }

    @Test
    fun `oversize bitmap still previews but is not retained`() = runBlocking {
        fake.answer = { sheet(320, 180, 2, 2) }
        val loader = loader(columns = 2, rows = 2, maxCacheBytes = 1L)
        try {
            val tile = assertNotNull(loader.tileAt(0))
            assertEquals(320, tile.width)
            assertEquals(180, tile.height)
            assertEquals(0L, loader.retainedSheetBytes())
            assertNotNull(loader.tileAt(10_000))
            assertEquals(2, fake.count())
        } finally {
            loader.release()
        }
    }

    @Test
    fun `retained allocations obey byte budget across multiple sheets`() = runBlocking {
        val image = sheet(320, 180, 2, 2)
        // RGB_565: 460800 bytes; even ARGB_8888 fits one, but three RGB sheets do not.
        val budget = 1_000_000L
        fake.answer = { image }
        val loader = loader(columns = 2, rows = 2, thumbnailCount = 12, maxCacheBytes = budget)
        try {
            for (position in listOf(0L, 40_000L, 80_000L, 0L)) {
                assertNotNull(loader.tileAt(position))
                assertTrue(loader.retainedSheetBytes() in 1L..budget)
            }
            loader.release()
            assertEquals(0L, loader.retainedSheetBytes())
            assertNull(loader.tileAt(0))
        } finally {
            loader.release()
        }
    }

    @Test
    fun `rapid scrubbing never starts more than two concurrent sheet downloads`() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val twoEntered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val image = sheet(320, 180, 2, 2)
        fake.answer = {
            val count = active.incrementAndGet()
            peak.updateAndGet { previous -> maxOf(previous, count) }
            if (count == 2) twoEntered.complete(Unit)
            try {
                runBlocking { gate.await() }
                image
            } finally {
                active.decrementAndGet()
            }
        }
        val loader = loader(columns = 2, rows = 2, thumbnailCount = 24)
        val requests = listOf(0L, 80_000L, 160_000L, 200_000L).map { position ->
            async { loader.tileAt(position) }
        }
        try {
            kotlinx.coroutines.withTimeout(5_000) { twoEntered.await() }
            assertEquals(2, active.get())
            gate.complete(Unit)
            for (request in requests) {
                assertNotNull(kotlinx.coroutines.withTimeout(5_000) { request.await() })
            }
            assertEquals(2, peak.get())
        } finally {
            gate.complete(Unit)
            loader.release()
        }
    }

    @Test
    fun `release prevents a held download from publishing a sheet`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val image = sheet(320, 180, 2, 2)
        fake.answer = {
            entered.complete(Unit)
            runBlocking { gate.await() }
            image
        }
        val loader = loader(columns = 2, rows = 2)
        val request = async { loader.tileAt(0) }
        try {
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            loader.release()
            gate.complete(Unit)
            assertNull(kotlinx.coroutines.withTimeout(5_000) { request.await() })
            assertEquals(0L, loader.retainedSheetBytes())
            assertNull(loader.tileAt(0))
            assertEquals(1, fake.count())
        } finally {
            gate.complete(Unit)
            loader.release()
        }
    }

    @Test
    fun `TV release drains cached decoders after a held request and rejects late tiles`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val image = sheet(320, 180, 2, 2)
        fake.answerFor = { index ->
            if (index == 1) {
                entered.complete(Unit)
                runBlocking { gate.await() }
            }
            image
        }
        val loader = TrickplayRegionLoader(
            media = fake.repository, itemId = itemId, mediaSourceId = version,
            tiles = TrickplayTiles(320, 180, 2, 2, 8, 10_000), targetWidth = 320,
        )
        try {
            val first = assertNotNull(loader.tileAt(0))
            assertEquals(1, loader.retainedDecoderCount())
            assertEquals(1, loader.retainedThumbnailCount())
            val held = async { loader.tileAt(40_000) }
            try {
                kotlinx.coroutines.withTimeout(5_000) { entered.await() }
                loader.release()
                assertEquals(0, loader.retainedThumbnailCount())
                gate.complete(Unit)
                assertNull(kotlinx.coroutines.withTimeout(5_000) { held.await() })
                assertEquals(0, loader.retainedDecoderCount())
                assertEquals(0, loader.retainedThumbnailCount())
                assertNull(loader.tileAt(0))
                loader.prefetch(40_000)
                assertEquals(2, fake.count())
                assertTrue(!first.isRecycled)
            } finally {
                gate.complete(Unit)
            }
        } finally {
            loader.release()
        }
    }

    @Test
    fun `TV cancelled download leaves no retained decoder and can retry`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val image = sheet(320, 180, 2, 2)
        val calls = AtomicInteger()
        fake.answer = {
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                // Deliberately emulate a transport that finishes after cancellation.
                runBlocking { gate.await() }
            }
            image
        }
        val loader = TrickplayRegionLoader(
            media = fake.repository, itemId = itemId, mediaSourceId = version,
            tiles = TrickplayTiles(320, 180, 2, 2, 4, 10_000), targetWidth = 320,
        )
        val pending = async { loader.tileAt(0) }
        try {
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            pending.cancel()
            gate.complete(Unit)
            kotlinx.coroutines.withTimeout(5_000) { pending.cancelAndJoin() }
            assertTrue(pending.isCancelled)
            assertEquals(0, loader.retainedDecoderCount())
            assertEquals(0, loader.retainedThumbnailCount())
            assertNotNull(loader.tileAt(0))
            assertEquals(2, fake.count())
            assertEquals(1, loader.retainedDecoderCount())
        } finally {
            gate.complete(Unit)
            loader.release()
        }
    }

    @Test
    fun `TV release is idempotent and never opens a new decoder`() = runBlocking {
        fake.answer = { sheet(320, 180, 2, 2) }
        val loader = TrickplayRegionLoader(
            media = fake.repository, itemId = itemId, mediaSourceId = version,
            tiles = TrickplayTiles(320, 180, 2, 2, 8, 10_000), targetWidth = 320,
        )
        val first = assertNotNull(loader.tileAt(0))
        loader.release()
        loader.release()
        assertEquals(0, loader.retainedDecoderCount())
        assertEquals(0, loader.retainedThumbnailCount())
        assertNull(loader.tileAt(0))
        loader.prefetch(40_000)
        assertEquals(1, fake.count())
        assertTrue(!first.isRecycled)
    }

    @Test
    fun `the TV loader asks for the version that plays and leaves a failed sheet alone`() =
        runBlocking {
            val loader =
                TrickplayRegionLoader(
                    media = fake.repository,
                    itemId = itemId,
                    mediaSourceId = version,
                    tiles = TrickplayTiles(320, 180, 10, 10, 100, 10_000),
                    targetWidth = 320,
                    nowMs = { now },
                )

            assertNull(loader.tileAt(0))
            assertNull(loader.tileAt(10_000))
            assertEquals(1, fake.count())
            assertEquals(version, fake.requests.single().mediaSourceId)

            now = TrickplaySheetFailures.RETRY_AFTER_MS
            assertNull(loader.tileAt(20_000))
            assertEquals(2, fake.count())
        }
}
