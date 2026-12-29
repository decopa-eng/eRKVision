package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.application.downloads.port.StoredSource
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadStage
import dev.jdtech.jellyfin.testing.FakeDownloader
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * CE (#426): cancelling a download that is not running removes it for good. Its source row (with
 * the partial file) is what brought it back at the next start.
 */
class DownloadQueueCancelTest {
    private val item = episode()

    /** The row an earlier attempt left: a partial file and the id of that attempt. */
    private val partialRow =
        StoredSource(
            id = "source".toMediaSourceId(),
            itemId = item.id,
            name = "Original",
            type = ItemSourceType.LOCAL,
            path = "/downloads/Show/S01/S01E01 - Episode.ts.download",
            downloadId = ROW_DOWNLOAD_ID,
        )

    private var storedSources = listOf(partialRow)
    private var failSourceRead = false
    private var online = true
    private val downloader = FakeDownloader()

    @Test
    fun `cancelling a download restored at start removes its partial download`() = runTest {
        downloader.active = listOf(Downloader.ActiveDownload(item, ROW_DOWNLOAD_ID, null, false))
        // No free slot, so the restored entry stays Pending as it does behind another download.
        val queue = queue(maxConcurrent = 0)
        queue.restoreAll()
        awaitState(queue) { it is DownloadStage.Queued }

        queue.remove(item.id)

        awaitCancelled(ROW_DOWNLOAD_ID)
    }

    @Test
    fun `cancelling a download that waits for its retry removes its partial download`() = runTest {
        downloader.startResult = DownloadStart.Started(ROW_DOWNLOAD_ID)
        downloader.progress = Downloader.Progress(EngineStatus.FAILED, 0, 0L, -1L)
        val queue = queue(maxConcurrent = 1)
        queue.enqueue(item)
        awaitState(queue) { it is DownloadStage.Queued && retried(queue) }

        queue.remove(item.id)

        awaitCancelled(ROW_DOWNLOAD_ID)
    }

    @Test
    fun `cancelling a failed download removes its partial download`() = runTest {
        downloader.startResult = START_FAILED
        val queue = queue(maxConcurrent = 1)
        queue.enqueue(item)
        awaitState(queue) { it is DownloadStage.Failed }

        queue.remove(item.id)

        awaitCancelled(ROW_DOWNLOAD_ID)
    }

    @Test
    fun `cancelling and re-enqueueing during a start cancels old task instead of attaching to new entry`() =
        runTest {
            storedSources = emptyList()
            val firstStartEntered = CompletableDeferred<Unit>()
            val releaseFirstStart = CompletableDeferred<Unit>()
            val secondStartEntered = CompletableDeferred<Unit>()
            val releaseSecondStart = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)

            downloader.onStart = { _ ->
                when (calls.incrementAndGet()) {
                    1 -> {
                        firstStartEntered.complete(Unit)
                        releaseFirstStart.await()
                        DownloadStart.Started(OLD_START_DOWNLOAD_ID)
                    }
                    else -> {
                        secondStartEntered.complete(Unit)
                        releaseSecondStart.await()
                        DownloadStart.Started(NEW_START_DOWNLOAD_ID)
                    }
                }
            }

            val queue = queue(maxConcurrent = 1)
            queue.enqueue(item, maxBitrate = 1_000_000)
            withTimeout(TIMEOUT_MS) { firstStartEntered.await() }

            queue.remove(item.id)
            awaitAbsent(queue)

            queue.enqueue(item, maxBitrate = 2_000_000)
            releaseFirstStart.complete(Unit)

            withTimeout(TIMEOUT_MS) { secondStartEntered.await() }
            awaitCancelled(OLD_START_DOWNLOAD_ID)

            val pendingNewEntry = queue.entries.value.single { it.id == item.id }
            assertIs<DownloadStage.Queued>(pendingNewEntry.stage)
            assertNull(pendingNewEntry.downloadId)
            assertEquals(2_000_000, pendingNewEntry.maxBitrate)

            releaseSecondStart.complete(Unit)
            awaitState(queue) { it is DownloadStage.Running }

            val finalEntry = queue.entries.value.single { it.id == item.id }
            assertEquals(NEW_START_DOWNLOAD_ID, finalEntry.downloadId)
            assertEquals(2_000_000, finalEntry.maxBitrate)
            assertEquals(listOf(item.id to OLD_START_DOWNLOAD_ID), downloader.cancelled.toList())
        }

    @Test
    fun `cancelling and re-enqueueing during a failing start does not fail the new entry`() =
        runTest {
            storedSources = emptyList()
            val firstStartEntered = CompletableDeferred<Unit>()
            val releaseFirstStart = CompletableDeferred<Unit>()
            val secondStartEntered = CompletableDeferred<Unit>()
            val releaseSecondStart = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)

            downloader.onStart = { _ ->
                when (calls.incrementAndGet()) {
                    1 -> {
                        firstStartEntered.complete(Unit)
                        releaseFirstStart.await()
                        START_FAILED
                    }
                    else -> {
                        secondStartEntered.complete(Unit)
                        releaseSecondStart.await()
                        DownloadStart.Started(NEW_START_DOWNLOAD_ID)
                    }
                }
            }

            val queue = queue(maxConcurrent = 1)
            queue.enqueue(item, maxBitrate = 1_000_000)
            withTimeout(TIMEOUT_MS) { firstStartEntered.await() }

            queue.remove(item.id)
            awaitAbsent(queue)

            queue.enqueue(item, maxBitrate = 2_000_000)
            releaseFirstStart.complete(Unit)

            withTimeout(TIMEOUT_MS) { secondStartEntered.await() }
            val pendingNewEntry = queue.entries.value.single { it.id == item.id }
            assertIs<DownloadStage.Queued>(pendingNewEntry.stage)
            assertEquals(2_000_000, pendingNewEntry.maxBitrate)

            releaseSecondStart.complete(Unit)
            awaitState(queue) { it is DownloadStage.Running }

            val finalEntry = queue.entries.value.single { it.id == item.id }
            assertEquals(NEW_START_DOWNLOAD_ID, finalEntry.downloadId)
            assertEquals(emptyList(), downloader.cancelled.toList())
        }

    @Test
    fun `cancelling during a start that fails offline does not re-persist the pending download`() =
        runTest {
            storedSources = emptyList()
            val startEntered = CompletableDeferred<Unit>()
            val releaseStart = CompletableDeferred<Unit>()

            downloader.onStart = { _ ->
                startEntered.complete(Unit)
                releaseStart.await()
                START_FAILED
            }

            val queue = queue(maxConcurrent = 1)
            queue.enqueue(item, maxBitrate = 1_000_000)
            withTimeout(TIMEOUT_MS) { startEntered.await() }

            queue.remove(item.id)
            awaitAbsent(queue)
            val savedBeforeFinish = downloader.savedPending.size

            online = false
            releaseStart.complete(Unit)

            awaitPumpIdle(queue)
            assertEquals(emptyList(), queue.entries.value)
            assertEquals(savedBeforeFinish, downloader.savedPending.size)
        }

    @Test
    fun `cancelling while persisting a wait-for-network retry drops the recreated pending row`() =
        runTest {
            storedSources = emptyList()
            val startEntered = CompletableDeferred<Unit>()
            val releaseStart = CompletableDeferred<Unit>()
            val saveEntered = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveCalls = AtomicInteger(0)

            downloader.onStart = { _ ->
                startEntered.complete(Unit)
                releaseStart.await()
                START_FAILED
            }
            downloader.onSavePending = {
                if (saveCalls.incrementAndGet() == 2) {
                    saveEntered.complete(Unit)
                    releaseSave.await()
                }
            }

            val queue = queue(maxConcurrent = 1)
            queue.enqueue(item, maxBitrate = 1_000_000)
            withTimeout(TIMEOUT_MS) { startEntered.await() }

            online = false
            releaseStart.complete(Unit)
            withTimeout(TIMEOUT_MS) { saveEntered.await() }

            queue.remove(item.id)
            awaitAbsent(queue)
            releaseSave.complete(Unit)

            awaitPumpIdle(queue)
            assertEquals(emptyList(), queue.entries.value)
            assertFalse(downloader.persistedPending.containsKey(item.id))
        }

    @Test
    fun `removing restored queued versions cancels every known id even when source rows cannot be read`() = runTest {
        downloader.active = listOf(
            Downloader.ActiveDownload(item, ROW_DOWNLOAD_ID, null, false),
            Downloader.ActiveDownload(item, OLD_START_DOWNLOAD_ID, null, false),
        )
        val queue = queue(maxConcurrent = 0)
        queue.restoreAll()
        assertEquals(2, queue.entries.value.size)
        assertEquals(setOf(ROW_DOWNLOAD_ID, OLD_START_DOWNLOAD_ID),
            queue.entries.value.mapNotNull { it.resumeDownloadId }.toSet())
        failSourceRead = true

        queue.remove(item.id)

        runQueueUntil({ "Known restored IDs were not cancelled" }, TIMEOUT_MS) {
            downloader.cancelled.size >= 2
        }
        awaitPumpIdle(queue)
        assertEquals(emptyList(), queue.entries.value)
        assertEquals(listOf(item.id to ROW_DOWNLOAD_ID, item.id to OLD_START_DOWNLOAD_ID),
            downloader.cancelled.toList())
    }

    @Test
    fun `removing restored versions deduplicates known and stored partial transfer ids`() = runTest {
        storedSources = listOf(partialRow,
            partialRow.copy(id = "second".toMediaSourceId(), downloadId = OLD_START_DOWNLOAD_ID),
            partialRow.copy(id = "extra".toMediaSourceId(), downloadId = NEW_START_DOWNLOAD_ID),
        )
        downloader.active = listOf(
            Downloader.ActiveDownload(item, ROW_DOWNLOAD_ID, null, false),
            Downloader.ActiveDownload(item, OLD_START_DOWNLOAD_ID, null, false),
        )
        val queue = queue(maxConcurrent = 0)
        queue.restoreAll()
        assertEquals(2, queue.entries.value.size)

        queue.remove(item.id)

        runQueueUntil({ "All unfinished versions were not cancelled" }, TIMEOUT_MS) {
            downloader.cancelled.size >= 3
        }
        awaitPumpIdle(queue)
        assertEquals(emptyList(), queue.entries.value)
        assertEquals(listOf(ROW_DOWNLOAD_ID, OLD_START_DOWNLOAD_ID, NEW_START_DOWNLOAD_ID),
            downloader.cancelled.map { it.second })
    }

    private fun retried(queue: DownloadQueue) =
        queue.entries.value.firstOrNull { it.id == item.id }?.retryCount == 1

    private fun TestScope.awaitAbsent(queue: DownloadQueue) {
        runQueueUntil({ "Entry was never removed: ${queue.entries.value}" }, TIMEOUT_MS) {
            queue.entries.value.none { it.id == item.id }
        }
    }

    private fun TestScope.awaitPumpIdle(queue: DownloadQueue) {
        runQueueUntil({ "Pump never went idle: ${queue.entries.value}" }, TIMEOUT_MS) {
            !queue.pumpActive.value
        }
    }

    private fun TestScope.awaitState(queue: DownloadQueue, matches: (DownloadStage) -> Boolean) {
        runQueueUntil({ "Entry never reached the state: ${queue.entries.value}" }, TIMEOUT_MS) {
            queue.entries.value.firstOrNull { it.id == item.id }?.stage?.let(matches) == true
        }
    }

    private fun TestScope.awaitCancelled(downloadId: Long) {
        runQueueWhile(TIMEOUT_MS) { downloader.cancelled.isEmpty() }
        assertEquals(listOf(item.id to downloadId), downloader.cancelled.toList())
    }

    private fun TestScope.queue(maxConcurrent: Int): DownloadQueue {
        return queueInVirtualTime(
            downloader = downloader,
            settings = TestDownloadSettings(maxConcurrentDownloads = maxConcurrent),
            downloadSources =
                queueSources(sources = { id ->
                    if (failSourceRead) throw IllegalStateException("synthetic source read failure")
                    storedSources.filter { it.itemId == id }
                }),
            connectivity =
                object : NetworkConnectivity {
                    override fun isOnline() = online

                    override fun isMetered() = false

                    override fun isRoaming() = false
                },
        )
    }

    private fun episode() =
        Episode(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Episode 1",
            originalTitle = null,
            overview = "",
            indexNumber = 1,
            indexNumberEnd = null,
            parentIndexNumber = 1,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = true,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = UUID.randomUUID().toString().toItemId(),
            seriesName = "Show",
            seasonId = UUID.randomUUID().toString().toItemId(),
            seasonName = "Season 1",
            communityRating = null,
            people = emptyList(),
            missing = false,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private companion object {
        const val ROW_DOWNLOAD_ID = 7L
        const val OLD_START_DOWNLOAD_ID = 11L
        const val NEW_START_DOWNLOAD_ID = 22L
        const val TIMEOUT_MS = 5_000L
    }
}
