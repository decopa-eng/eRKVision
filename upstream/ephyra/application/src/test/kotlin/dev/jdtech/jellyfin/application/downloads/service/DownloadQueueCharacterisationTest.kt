package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.DownloadText
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.application.server.port.ServerAvailability
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadStage
import dev.jdtech.jellyfin.domain.downloads.model.Transfer
import dev.jdtech.jellyfin.domain.downloads.rule.estimateCappedDownloadSize
import dev.jdtech.jellyfin.testing.FakeDownloader
import dev.jdtech.jellyfin.testing.FakeDownloader.SavedPending
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * #970, ADR 0003, PR 1: the rows of the download state machine's table that no test pinned, each
 * checked against the queue as it is today. The machine of PR 2 has to reproduce every one of them;
 * a test here that has to change is a change of behaviour, which is a `fix` PR of its own and never
 * part of the move. The row numbers are those of the table in
 * `docs/architecture/adr/0003-playback-and-download-use-cases.md`.
 *
 * PR 4 injected the queue's clocks, dispatcher and scope, so these tests run in virtual time
 * (`QueueVirtualTime.kt`). Rows 21 and 22 need a download with its retries used up: [lastAttempt]
 * runs the 12.5 minutes of backoff that takes in no real time.
 */
class DownloadQueueCharacterisationTest {
    private val first = episode(1)
    private val second = episode(2)
    private var mediaRetryGate: CompletableDeferred<Unit>? = null
    /**
     * Every start succeeds with [START_ID] unless the test says otherwise; the engine has a task
     * only for the ids a start returned. Its batched poll leaves out an id it has no task for, so
     * the queue meets row 15; `DownloaderImpl` reports such an id as failed instead (rows 19 to
     * 21).
     */
    private val downloader =
        object : FakeDownloader() {
                override suspend fun getProgress(downloadIds: List<Long>) =
                    super.getProgress(downloadIds).filterKeys { it in startedIds }

                override suspend fun retryFailedMediaStreams(item: Item, downloadId: Long?) {
                    super.retryFailedMediaStreams(item, downloadId)
                    mediaRetryGate?.await()
                }
            }
            .apply {
                startResult = DownloadStart.Started(START_ID)
                engineKnowsStartedIdsOnly = true
            }
    private val connectivity = FakeConnectivity()
    private val availability = FakeAvailability()
    private val database = FakeDatabase()
    private val notices = RecordedNotices()
    private val observer = CoroutineScope(Dispatchers.Unconfined)

    @AfterEach
    fun tearDown() {
        observer.cancel()
        // The queue needs no cleanup: it runs on the test's backgroundScope, which runTest cancels.
    }

    // Row 1: an enqueue saves the pending row; enqueueAll adds one entry per item, in order.

    @Test
    fun `row 1, an enqueue saves the pending row with the quality and who queued it`() = runTest {
        connectivity.online = false
        val queue = queue()
        queue.enqueue(first, maxBitrate = 2_000_000, smartQueued = true)

        val entry = awaitEntry(queue, first) { it.waitingForNetwork }
        assertIs<DownloadStage.Queued>(entry.stage)
        assertEquals(2_000_000, entry.maxBitrate)
        assertTrue(entry.smartQueued)
        assertEquals(
            listOf(SavedPending(first.id, entry.addedAt, 2_000_000, true)),
            downloader.savedPending.toList(),
        )
        assertEquals(emptyList(), downloader.removedPending.toList())
    }

    @Test
    fun `row 1, enqueueAll adds one entry per item in the given order and saves a row for each`() =
        runTest {
            connectivity.online = false
            val queue = queue()
            queue.enqueueAll(listOf(second, first), maxBitrate = 1_000_000)

            await(queue) { entries -> entries.size == 2 && entries.all { it.waitingForNetwork } }
            val entries = queue.entries.value
            assertEquals(listOf(second.id, first.id), entries.map { it.id })
            assertTrue(entries[0].addedAt < entries[1].addedAt)
            assertTrue(entries.all { it.maxBitrate == 1_000_000 && !it.smartQueued })
            assertEquals(
                listOf(
                    SavedPending(second.id, entries[0].addedAt, 1_000_000, false),
                    SavedPending(first.id, entries[1].addedAt, 1_000_000, false),
                ),
                downloader.savedPending.toList(),
            )
        }

    @Test
    fun `bulk duplicate item ids create one ordered entry and one persisted row each`() = runTest {
        connectivity.online = false
        val queue = queue()
        queue.enqueueAll(listOf(second, first, second, first), maxBitrate = 1_000_000)

        val entries = queue.entries.value
        assertEquals(listOf(second.id, first.id), entries.map { it.id })
        assertTrue(entries[0].addedAt < entries[1].addedAt)
        assertEquals(listOf(second.id, first.id), downloader.savedPending.map { it.itemId })
        assertTrue(entries.all { it.maxBitrate == 1_000_000 })
    }

    @Test
    fun `bulk repeated smart item is claimed once while new items stay unique`() = runTest {
        connectivity.online = false
        val queue = queue()
        queue.enqueue(first, maxBitrate = 2_000_000, smartQueued = true)
        awaitEntry(queue, first) { it.waitingForNetwork }

        queue.enqueueAll(listOf(first, second, first, second), maxBitrate = 1_000_000)

        val entries = queue.entries.value
        assertEquals(setOf(first.id, second.id), entries.map { it.id }.toSet())
        assertEquals(2, entries.size)
        assertFalse(entries.single { it.id == first.id }.smartQueued)
        assertEquals(2_000_000, entries.single { it.id == first.id }.maxBitrate)
        assertEquals(listOf("clearSmartQueued"), database.cleared(first.id))
        assertEquals(listOf(first.id, second.id), downloader.savedPending.map { it.itemId })
    }

    // Row 2: an enqueue of a failed or finished download starts it afresh.

    @Test
    fun `row 2, an enqueue of a failed download queues it afresh with the new quality`() = runTest {
        downloader.onStart = { START_FAILED }
        val queue = queue()
        queue.enqueue(first, maxBitrate = 1_000_000)
        val failed = awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
        assertTrue(failed.retryWhenServerReturns)

        connectivity.online = false
        queue.enqueue(first, maxBitrate = 3_000_000)

        val fresh = awaitEntry(queue, first) { it.stage is DownloadStage.Queued }
        assertEquals(3_000_000, fresh.maxBitrate)
        assertEquals(0, fresh.retryCount)
        assertNull(fresh.retryAt)
        assertFalse(fresh.retryWhenServerReturns)
        assertNull(fresh.downloadId)
        assertTrue(fresh.addedAt >= failed.addedAt)
        assertEquals(1, queue.entries.value.size)
        assertEquals(
            SavedPending(first.id, fresh.addedAt, 3_000_000, false),
            downloader.savedPending.last(),
        )
    }

    @Test
    fun `row 2, an enqueue of a finished download queues it afresh`() = runTest {
        val queue = queue()
        queue.enqueue(first)
        val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
        downloader.progressOf[running.downloadId!!] = SUCCEEDED
        awaitEntry(queue, first) { it.stage is DownloadStage.Finished }

        connectivity.online = false
        queue.enqueue(first, maxBitrate = 4_000_000)

        val fresh = awaitEntry(queue, first) { it.stage is DownloadStage.Queued }
        assertEquals(4_000_000, fresh.maxBitrate)
        assertEquals(0, fresh.progress)
        assertNull(fresh.downloadId)
        assertNull(fresh.startedAt)
        assertEquals(1, queue.entries.value.size)
        assertEquals(
            SavedPending(first.id, fresh.addedAt, 4_000_000, false),
            downloader.savedPending.last(),
        )
    }

    // Row 3: the user asking for a download Smart Downloads queued makes it theirs.

    @Test
    fun `row 3, a user enqueue of a queued smart download makes it the user's, rows too`() =
        runTest {
            connectivity.online = false
            val queue = queue()
            queue.enqueue(first, maxBitrate = 1_000_000, smartQueued = true)
            awaitEntry(queue, first) { it.waitingForNetwork }

            queue.enqueue(first, maxBitrate = 5_000_000)

            val entry = queue.entries.value.single()
            assertFalse(entry.smartQueued)
            // Only the mark changes: the quality stays and no row is saved again.
            assertEquals(1_000_000, entry.maxBitrate)
            assertEquals(1, downloader.savedPending.size)
            assertEquals(listOf("clearSmartQueued"), database.cleared(first.id))
        }

    @Test
    fun `row 3, a user enqueue of a running smart download makes it the user's`() = runTest {
        val queue = queue()
        queue.enqueue(first, smartQueued = true)
        awaitEntry(queue, first) { it.stage is DownloadStage.Running }

        queue.enqueueAll(listOf(first))

        val entry = queue.entries.value.single()
        assertIs<DownloadStage.Running>(entry.stage)
        assertFalse(entry.smartQueued)
        assertEquals(listOf("clearSmartQueued"), database.cleared(first.id))
        assertEquals(1, downloader.starts.size)
    }

    // Row 4: any other enqueue of a live download changes nothing.

    @Test
    fun `row 4, another enqueue of a live download changes nothing`() = runTest {
        connectivity.online = false
        val queue = queue()
        queue.enqueue(first, maxBitrate = 1_000_000)
        val before = awaitEntry(queue, first) { it.waitingForNetwork }

        queue.enqueue(first, maxBitrate = 2_000_000)
        queue.enqueue(first, maxBitrate = 3_000_000, smartQueued = true)
        queue.enqueueAll(listOf(first), maxBitrate = 4_000_000)

        assertEquals(listOf(before), queue.entries.value)
        assertEquals(1, downloader.savedPending.size)
        assertEquals(emptyList(), database.cleared(first.id))
    }

    // Row 7: a start that lands after the download was removed cancels its engine task.

    @Test
    fun `row 7, a start that succeeds after a remove cancels its download and adds nothing`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            downloader.onStart = {
                entered.complete(Unit)
                release.await()
                DownloadStart.Started(START_ID)
            }
            val queue = queue()
            queue.enqueue(first)
            withTimeout(TIMEOUT_MS) { entered.await() }
            queue.remove(first.id)
            awaitAbsent(queue, first)
            release.complete(Unit)

            awaitCondition("the orphaned start was never cancelled") {
                downloader.cancelled.isNotEmpty()
            }
            assertEquals(listOf(first.id to START_ID), downloader.cancelled.toList())
            letQueueRun(SETTLE_MS)
            assertEquals(emptyList(), queue.entries.value)
        }

    // Rows 12 and 13: the engine pauses and goes on; a paused download keeps its slot.

    @Test
    fun `rows 12 and 13, a paused download keeps its slot and runs again when the engine does`() =
        runTest {
            val queue = queue(maxConcurrent = 1)
            queue.enqueueAll(listOf(first, second))
            val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
            val id = running.downloadId!!

            downloader.progressOf[id] = Downloader.Progress(EngineStatus.PAUSED, 10, 100L, 1_000L)
            awaitEntry(queue, first) { it.stage is DownloadStage.Paused }
            letQueueRun(SETTLE_MS)
            assertIs<DownloadStage.Queued>(entry(queue, second).stage)
            assertEquals(1, downloader.starts.size)

            // The engine's pending counts as running too.
            downloader.progressOf[id] = Downloader.Progress(EngineStatus.PENDING, 10, 100L, 1_000L)
            awaitEntry(queue, first) { it.stage is DownloadStage.Running }

            downloader.progressOf[id] = Downloader.Progress(EngineStatus.PAUSED, 10, 100L, 1_000L)
            awaitEntry(queue, first) { it.stage is DownloadStage.Paused }
            downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 20, 200L, 1_000L)
            awaitEntry(queue, first) { it.stage is DownloadStage.Running }
            assertIs<DownloadStage.Queued>(entry(queue, second).stage)
        }

    // Row 14: progress, bytes and the estimated size of a transcode.

    @Test
    fun `row 14, progress and bytes are published as the engine reports them`() = runTest {
        val queue = queue()
        queue.enqueue(first)
        val id = awaitEntry(queue, first) { it.downloadId != null }.downloadId!!

        downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 40, 400L, 1_000L)

        val entry = awaitEntry(queue, first) { it.progress == 40 }
        assertEquals(400L, entry.bytesDownloaded)
        assertEquals(1_000L, entry.totalBytes)
        assertFalse(entry.totalBytesEstimated)
    }

    @Test
    fun `slow media stream retry is not duplicated and completion permits another retry`() = runTest {
        val gate = CompletableDeferred<Unit>()
        mediaRetryGate = gate
        val queue = queue(maxConcurrent = 1)
        queue.enqueue(first)
        val id = awaitEntry(queue, first) { it.downloadId != null }.downloadId!!
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 10, 100L, 1000L)
        awaitCondition("initial media stream retry missing") { downloader.mediaStreamRetries.size == 1 }
        letQueueRun(65_000L)
        assertEquals(1, downloader.mediaStreamRetries.size)
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 20, 200L, 1000L)
        awaitEntry(queue, first) { it.bytesDownloaded == 200L }
        assertEquals(1, downloader.mediaStreamRetries.size)
        mediaRetryGate = null
        gate.complete(Unit)
        awaitCondition("retry did not resume after completion") { downloader.mediaStreamRetries.size == 2 }
        letQueueRun(10_000L)
        assertEquals(listOf(first.id, first.id), downloader.mediaStreamRetries.toList())
    }

    @Test
    fun `media stream retry throttle ignores wall clock jumps and paused or pending snapshots`() = runTest {
        var offset = 0L
        val queue = queueInVirtualTime(
            downloader = downloader,
            settings = TestDownloadSettings(maxConcurrentDownloads = 1),
            downloadSources = database.sources,
            connectivity = connectivity,
            wallClockOffsetMs = { offset },
        )
        queue.enqueue(first)
        val id = awaitEntry(queue, first) { it.downloadId != null }.downloadId!!
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 10, 100L, 1000L)
        awaitCondition("initial media stream retry missing") { downloader.mediaStreamRetries.size == 1 }
        offset = 3_600_000L
        letQueueRun(10_000L)
        assertEquals(1, downloader.mediaStreamRetries.size)
        offset = -3_600_000L
        letQueueRun(21_000L)
        assertEquals(2, downloader.mediaStreamRetries.size)
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.PAUSED, 10, 100L, 1000L)
        awaitEntry(queue, first) { it.stage is DownloadStage.Paused }
        letQueueRun(35_000L)
        assertEquals(2, downloader.mediaStreamRetries.size)
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.PENDING, 10, 100L, 1000L)
        awaitEntry(queue, first) { it.stage is DownloadStage.Running }
        letQueueRun(35_000L)
        assertEquals(2, downloader.mediaStreamRetries.size)
        downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 20, 200L, 1000L)
        awaitCondition("media stream retry did not resume") { downloader.mediaStreamRetries.size == 3 }
        assertEquals(listOf(first.id, first.id, first.id), downloader.mediaStreamRetries.toList())
    }

    @Test
    fun `paused and pending downloads clear rate and resumed transfer starts a new sample`() = runTest {
        val queue = queue(maxConcurrent = 1)
        queue.enqueue(first)
        val id = awaitEntry(queue, first) { it.downloadId != null }.downloadId!!
        fun report(status: EngineStatus, bytes: Long) {
            downloader.progressOf[id] = Downloader.Progress(status, 10, bytes, 1_000_000L)
        }
        report(EngineStatus.RUNNING, 100L)
        awaitEntry(queue, first) { it.bytesDownloaded == 100L }
        report(EngineStatus.RUNNING, 2100L)
        assertEquals(2000L, awaitEntry(queue, first) { it.bytesDownloaded == 2100L }.bytesPerSecond)
        report(EngineStatus.PAUSED, 2100L)
        assertEquals(0L, awaitEntry(queue, first) { it.stage is DownloadStage.Paused }.bytesPerSecond)
        letQueueRun(65_000L)
        report(EngineStatus.PENDING, 2200L)
        assertEquals(0L, awaitEntry(queue, first) { it.bytesDownloaded == 2200L }.bytesPerSecond)
        letQueueRun(10_000L)
        report(EngineStatus.RUNNING, 2500L)
        assertEquals(0L, awaitEntry(queue, first) { it.bytesDownloaded == 2500L }.bytesPerSecond)
        report(EngineStatus.RUNNING, 3500L)
        assertEquals(1000L, awaitEntry(queue, first) { it.bytesDownloaded == 3500L }.bytesPerSecond)
    }

    @Test
    fun `download speed ignores wall clock jumps and recovers from a reset counter`() = runTest {
        var offset = 0L
        val queue = queueInVirtualTime(
            downloader = downloader,
            settings = TestDownloadSettings(maxConcurrentDownloads = 1),
            downloadSources = database.sources,
            connectivity = connectivity,
            wallClockOffsetMs = { offset },
        )
        queue.enqueue(first)
        val id = awaitEntry(queue, first) { it.downloadId != null }.downloadId!!
        fun report(bytes: Long) {
            downloader.progressOf[id] = Downloader.Progress(EngineStatus.RUNNING, 10, bytes, 1_000_000L)
        }
        report(100L)
        awaitEntry(queue, first) { it.bytesDownloaded == 100L }
        offset = 3_600_000L
        report(2100L)
        assertEquals(2000L, awaitEntry(queue, first) { it.bytesDownloaded == 2100L }.bytesPerSecond)
        offset = -3_600_000L
        report(4100L)
        assertEquals(2000L, awaitEntry(queue, first) { it.bytesDownloaded == 4100L }.bytesPerSecond)
        report(50L)
        assertEquals(0L, awaitEntry(queue, first) { it.bytesDownloaded == 50L }.bytesPerSecond)
        report(1050L)
        assertEquals(1000L, awaitEntry(queue, first) { it.bytesDownloaded == 1050L }.bytesPerSecond)
    }

    @Test
    fun `row 14, a transcode of unknown length is estimated from its quality cap`() = runTest {
        // Ten minutes at 8 Mbit/s: 600 MB.
        val capped = episode(3, runtimeTicks = 600L * 10_000_000L)
        val queue = queue()
        queue.enqueue(capped, maxBitrate = 8_000_000)
        val running = awaitEntry(queue, capped) { it.downloadId != null }
        assertTrue(running.isTranscode)

        downloader.progressOf[running.downloadId!!] =
            Downloader.Progress(EngineStatus.RUNNING, -1, 150_000_000L, -1L)

        val entry = awaitEntry(queue, capped) { it.totalBytesEstimated }
        val estimate = estimateCappedDownloadSize(capped.runtimeTicks, 8_000_000)
        assertEquals(600_000_000L, estimate)
        assertEquals(estimate, entry.totalBytes)
        assertEquals(25, entry.progress)
    }

    // Rows 15 and 33: a download the engine does not know, as after restore(item, downloadId).

    @Test
    fun `rows 15 and 33, a restored download without an engine task waits for its first retry`() =
        runTest {
            downloader.startedIds.clear()
            val queue = queue()
            val before = wallClock()
            queue.restore(first, RESTORED_ID)

            val waiting =
                awaitEntry(queue, first) { it.stage is DownloadStage.Queued && it.retryCount == 1 }
            assertNull(waiting.downloadId)
            assertTrue(waiting.retryAt!! in (before + 30_000L)..(before + 40_000L))
            assertEquals(
                SavedPending(first.id, waiting.addedAt, null, false),
                downloader.savedPending.single(),
            )
            assertEquals(0, downloader.starts.size)
            assertEquals(0, notifications().size)
        }

    @Test
    fun `row 33, restore replaces a failed entry and leaves a live one alone`() = runTest {
        downloader.onStart = { START_FAILED }
        val queue = queue()
        queue.enqueue(first)
        awaitEntry(queue, first) { it.stage is DownloadStage.Failed }

        downloader.startedIds.add(RESTORED_ID)
        queue.restore(first, RESTORED_ID)
        val restored = entry(queue, first)
        assertIs<DownloadStage.Running>(restored.stage)
        assertEquals(RESTORED_ID, restored.downloadId)

        queue.restore(first, RESTORED_ID + 1)
        assertEquals(RESTORED_ID, entry(queue, first).downloadId)
    }

    // Row 18: a failed finalize ends with the failure notice.

    @Test
    fun `row 18, a failed finalize posts the failure notice`() = runTest {
        downloader.finalize = { false }
        val queue = queue()
        queue.enqueue(first)
        val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
        downloader.progressOf[running.downloadId!!] = SUCCEEDED

        val failed = awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
        assertFalse(failed.retryWhenServerReturns)
        assertEquals(listOf(first.id), awaitNotifications(1))
    }

    // Row 21: retries used up. Flagged only without a status; the notice either way.

    @Test
    fun `row 21, an engine failure without a status after the last retry fails flagged, with the notice`() =
        runTest {
            val queue = queue()
            lastAttempt(queue, Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L))
            val saved = downloader.savedPending.toList()

            val failed = awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
            assertNull(failed.failure)
            assertTrue(failed.retryWhenServerReturns)
            assertEquals(3, failed.retryCount)
            assertEquals(listOf(first.id), awaitNotifications(1))
            // A failure that stays failed keeps no pending row of its own making.
            assertEquals(saved, downloader.savedPending.toList())
        }

    @Test
    fun `row 21, a server error after the last retry fails with its status, not flagged`() =
        runTest {
            val queue = queue()
            lastAttempt(
                queue,
                Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L, httpStatus = 503),
            )

            val failed = awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
            val error = failed.failure
            assertEquals(listOf<Any>(503), (error as DownloadText.Resource).args.toList())
            assertFalse(failed.retryWhenServerReturns)
            assertEquals(listOf(first.id), awaitNotifications(1))
        }

    @Test
    fun `row 21, afterFailure flags a used-up failure only when it has no status`() {
        val refused = usedUp(first, failure = DownloadText.Resource(1, 503))
        assertFalse(
            DownloadQueue.afterFailure(refused, permanent = false, now = 0L).retryWhenServerReturns,
        )
        val unanswered = usedUp(first, failure = null)
        assertTrue(
            DownloadQueue.afterFailure(unanswered, permanent = false, now = 0L)
                .retryWhenServerReturns,
        )
    }

    // Row 22: the server confirmed while the poll that fails the download was deciding.

    @Test
    fun `row 22, a confirmation during the failing poll queues the flagged failure again`() =
        runTest {
            val queue = queue()
            lastAttempt(queue, Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L))
            val starts = downloader.starts.size
            downloader.onStart = { DownloadStart.Started(START_ID) }
            val confirmedOnce = AtomicInteger()
            downloader.onPoll = {
                // After the poll took its time and before it publishes the failure.
                if (confirmedOnce.getAndIncrement() == 0) {
                    availability.confirm()
                    delay(SETTLE_MS)
                }
            }

            // Queued again as by Retry, so it starts at once with its counters at 0.
            val again =
                awaitEntry(queue, first) {
                    it.stage is DownloadStage.Running && it.downloadId == START_ID
                }
            assertEquals(0, again.retryCount)
            assertFalse(again.retryWhenServerReturns)
            assertEquals(starts + 1, downloader.starts.size)
            // It was failed for good first, so the notice went out.
            assertEquals(listOf(first.id), awaitNotifications(1))
        }

    // PR 4: what took minutes of real time, in virtual time.

    @Test
    fun `row 19, each auto-retry waits for its backoff of 30 s, 2 min and 10 min`() = runTest {
        val startedAt = CopyOnWriteArrayList<Long>()
        downloader.onStart = {
            startedAt.add(wallClock())
            DownloadStart.Started(SEEDED_ID)
        }
        downloader.progressOf[SEEDED_ID] = Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L)
        val queue = queue()
        queue.enqueue(first)

        runQueueUntil({ "Never failed: ${queue.entries.value}" }, 20 * 60_000L, 100L) {
            entry(queue, first).stage is DownloadStage.Failed
        }
        assertEquals(4, startedAt.size)
        // Each attempt fails at the poll after its start (1 s), then waits for its backoff; the
        // pump looks again every second.
        val waits = startedAt.zipWithNext { earlier, later -> later - earlier }
        for ((wait, backoff) in waits.zip(listOf(30_000L, 120_000L, 600_000L))) {
            assertTrue(wait in backoff..backoff + 2_000L, "Waited $wait ms for $backoff: $waits")
        }
    }

    @Test
    fun `row 22, a confirmation from before the failing poll leaves the failure failed`() =
        runTest {
            val queue = queue()
            lastAttempt(queue, Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L))
            val starts = downloader.starts.size
            // The server answers while the last attempt runs, before the poll that fails it.
            availability.confirm()
            letQueueRun(1)

            val failed = awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
            assertTrue(failed.retryWhenServerReturns)
            letQueueRun(SETTLE_MS)
            assertTrue(entry(queue, first).stage is DownloadStage.Failed)
            assertEquals(starts, downloader.starts.size)
        }

    @Test
    fun `row 24, a download whose retries ran out unanswered goes on when the server returns`() =
        runTest {
            val queue = queue()
            lastAttempt(queue, Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L))
            awaitEntry(queue, first) { it.stage is DownloadStage.Failed }
            val starts = downloader.starts.size
            downloader.onStart = { DownloadStart.Started(START_ID) }

            availability.confirm()

            val again =
                awaitEntry(queue, first) {
                    it.stage is DownloadStage.Running && it.downloadId == START_ID
                }
            assertEquals(0, again.retryCount)
            assertEquals(starts + 1, downloader.starts.size)
        }

    // Row 27: a remove while the download finalizes.

    @Test
    fun `row 27, a remove during the finalize cancels the download and drops the late result`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            downloader.finalize = {
                entered.complete(Unit)
                release.await()
                true
            }
            val queue = queue()
            val published = CopyOnWriteArrayList<List<DownloadQueue.Entry>>()
            queue.enqueue(first)
            val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
            downloader.progressOf[running.downloadId!!] = SUCCEEDED

            withTimeout(TIMEOUT_MS) { entered.await() }
            queue.remove(first.id)
            awaitAbsent(queue, first)
            queue.entries.onEach { published.add(it) }.launchIn(observer)
            awaitCondition("the finalizing download was never cancelled") {
                downloader.cancelled.isNotEmpty()
            }
            release.complete(Unit)
            awaitIdle(queue)

            assertEquals(listOf(first.id to START_ID), downloader.cancelled.toList())
            assertTrue(published.all { entries -> entries.isEmpty() }, "Came back: $published")
            assertEquals(0, notifications().size)
        }

    // Row 28: a finished download leaves the list; its files stay.

    @Test
    fun `row 28, a remove of a finished download only drops it from the list`() = runTest {
        val queue = queue()
        queue.enqueue(first)
        val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
        downloader.progressOf[running.downloadId!!] = SUCCEEDED
        awaitEntry(queue, first) { it.stage is DownloadStage.Finished }

        queue.remove(first.id)

        awaitAbsent(queue, first)
        letQueueRun(SETTLE_MS)
        assertEquals(emptyList(), downloader.cancelled.toList())
    }

    @Test
    fun `row 28, clearCompleted drops only the finished downloads`() = runTest {
        val queue = queue(maxConcurrent = 1)
        queue.enqueue(first)
        val running = awaitEntry(queue, first) { it.stage is DownloadStage.Running }
        downloader.progressOf[running.downloadId!!] = SUCCEEDED
        awaitEntry(queue, first) { it.stage is DownloadStage.Finished }
        connectivity.online = false
        queue.enqueue(second)
        awaitEntry(queue, second) { it.waitingForNetwork }

        queue.clearCompleted()

        awaitAbsent(queue, first)
        assertEquals(listOf(second.id), queue.entries.value.map { it.id })
        assertEquals(emptyList(), downloader.cancelled.toList())
    }

    // Row 30, with row 29 next to it: what restoreAll puts back, and in what order.

    @Test
    fun `rows 29 and 30, a restored partial starts before older pending rows`() = runTest {
        connectivity.online = false
        val queued = wallClock() - 60_000L
        val third = episode(3)
        downloader.pending =
            listOf(
                Downloader.PendingDownload(third, queued + 1, maxBitrate = null, false),
                Downloader.PendingDownload(second, queued, maxBitrate = 2_000_000, true),
            )
        downloader.active =
            listOf(Downloader.ActiveDownload(first, OLD_ID, maxBitrate = null, smartQueued = false))
        val queue = queue(maxConcurrent = 1)

        queue.restoreAll()

        await(queue) { entries -> entries.size == 3 && entries.all { it.waitingForNetwork } }
        val restored = entry(queue, second)
        assertIs<DownloadStage.Queued>(restored.stage)
        assertEquals(queued, restored.addedAt)
        assertEquals(2_000_000, restored.maxBitrate)
        assertTrue(restored.smartQueued)
        val restoredOrder = queue.entries.value.map { it.id }
        // Nothing is saved or removed: the rows are already there.
        assertEquals(emptyList(), downloader.savedPending.toList())
        assertEquals(emptyList(), downloader.removedPending.toList())

        connectivity.online = true
        awaitCondition("No restored download started") { downloader.starts.isNotEmpty() }
        assertEquals(first.id, downloader.starts.single().item.id)
        assertEquals(OLD_ID, downloader.starts.single().resumeDownloadId)
        assertEquals(listOf(first.id, second.id, third.id), restoredOrder)
    }

    @Test
    fun `server recovery starts the earliest eligible episode`() = runTest {
        val third = episode(3)
        val fourth = episode(4)
        val queued = wallClock() - 60_000L
        downloader.active = listOf(Downloader.ActiveDownload(first, OLD_ID, null, false))
        downloader.pending =
            listOf(second, third, fourth).mapIndexed { index, item ->
                Downloader.PendingDownload(item, queued + index, null, false)
            }
        var serverUp = true
        downloader.onStart = { call ->
            when {
                !serverUp -> START_FAILED
                call.item.id == first.id -> DownloadStart.Started(OLD_ID)
                else -> DownloadStart.Started(START_ID)
            }
        }
        val queue = queue(maxConcurrent = 1)
        queue.restoreAll()
        awaitEntry(queue, first) { it.stage is DownloadStage.Running }

        serverUp = false
        downloader.progressOf[OLD_ID] = Downloader.Progress(EngineStatus.FAILED, -1, 0L, -1L)
        awaitEntry(queue, third) { it.stage is DownloadStage.Failed }
        assertTrue(entry(queue, second).stage is DownloadStage.Failed)
        val retryAt = checkNotNull(entry(queue, first).retryAt)
        assertTrue(retryAt > wallClock())

        serverUp = true
        availability.confirm()
        awaitCondition("No episode started after the server returned") {
            downloader.starts.size == 4
        }
        assertTrue(retryAt > wallClock())
        assertEquals(
            listOf(first.id, second.id, third.id, second.id),
            downloader.starts.map { it.item.id },
        )
        assertEquals(queued, entry(queue, second).addedAt)
        assertEquals(queued + 1, entry(queue, third).addedAt)
        assertEquals(queued + 1, downloader.persistedPending.getValue(third.id).addedAt)
        assertEquals(
            listOf(second.id, first.id, third.id, fourth.id),
            queue.entries.value.map { it.id },
        )
    }

    /** A download failed in its last transfer, with the words [failure]. */
    private fun usedUp(item: Item, failure: DownloadText?) =
        failedEntry(
            item,
            failure,
            retryCount = 3,
            transfer = Transfer(SEEDED_ID, startedAt = 0L, isTranscode = false),
        )

    /**
     * Brings [first] to its last attempt: every start gets [SEEDED_ID], which the engine fails with
     * [failure], until the three retries are used up (30 s, 2 min and 10 min of backoff, in virtual
     * time). Returns while that attempt runs; the next poll reports [failure] for it.
     */
    private suspend fun TestScope.lastAttempt(queue: DownloadQueue, failure: Downloader.Progress) {
        downloader.onStart = { DownloadStart.Started(SEEDED_ID) }
        downloader.progressOf[SEEDED_ID] = failure
        queue.enqueue(first)
        runQueueUntil(
            { "Never reached the last attempt: ${queue.entries.value}" },
            20 * 60_000L,
            100L,
        ) {
            queue.entries.value.any { it.retryCount == 3 && it.stage is DownloadStage.Running }
        }
    }

    /** The items of the failure notices, in order (step 6: the notice is a port). */
    private fun notifications(): List<ItemId> = notices.items.map { it.id }

    private fun TestScope.awaitNotifications(count: Int): List<ItemId> {
        awaitCondition("Expected $count notices: ${notifications()}") {
            notifications().size >= count
        }
        letQueueRun(SETTLE_MS)
        return notifications()
    }

    private fun entry(queue: DownloadQueue, item: Item) =
        queue.entries.value.first { it.id == item.id }

    private fun TestScope.awaitEntry(
        queue: DownloadQueue,
        item: Item,
        matches: (DownloadQueue.Entry) -> Boolean,
    ): DownloadQueue.Entry {
        fun found() = queue.entries.value.firstOrNull { it.id == item.id }?.takeIf(matches)
        runQueueUntil({ "${item.name} never reached the state: ${queue.entries.value}" }) {
            found() != null
        }
        return found()!!
    }

    private fun TestScope.await(
        queue: DownloadQueue,
        matches: (List<DownloadQueue.Entry>) -> Boolean,
    ) {
        awaitCondition("The queue never reached the state: ${queue.entries.value}") {
            matches(queue.entries.value)
        }
    }

    private fun TestScope.awaitAbsent(queue: DownloadQueue, item: Item) {
        awaitCondition("${item.name} was never removed: ${queue.entries.value}") {
            queue.entries.value.none { it.id == item.id }
        }
    }

    private fun TestScope.awaitIdle(queue: DownloadQueue) {
        awaitCondition("The pump never went idle: ${queue.entries.value}") {
            !queue.pumpActive.value
        }
    }

    private fun TestScope.awaitCondition(message: String, condition: () -> Boolean) {
        runQueueUntil({ message }, condition = condition)
    }

    private fun TestScope.queue(maxConcurrent: Int = 2): DownloadQueue =
        queueInVirtualTime(
            downloader = downloader,
            settings = TestDownloadSettings(maxConcurrentDownloads = maxConcurrent),
            downloadSources = database.sources,
            connectivity = connectivity,
            serverAvailability = availability,
            failureNotice = notices,
        )

    /** The download store: no source rows, and a record of the Smart Downloads marks cleared. */
    private class FakeDatabase {
        private val calls = CopyOnWriteArrayList<Pair<String, ItemId>>()

        fun cleared(itemId: ItemId) = calls.filter { it.second == itemId }.map { it.first }

        val sources = queueSources(onClearSmartQueued = { calls.add("clearSmartQueued" to it) })
    }

    private class FakeConnectivity : NetworkConnectivity {
        @Volatile var online = true

        override fun isOnline() = online

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    private class FakeAvailability : ServerAvailability {
        private val confirmed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val serverConfirmed = confirmed

        /** Waits for the queue to listen, as the app's server watcher starts before it does. */
        suspend fun confirm() {
            confirmed.subscriptionCount.first { it > 0 }
            confirmed.emit(Unit)
        }
    }

    private companion object {
        const val TIMEOUT_MS = QUEUE_TIMEOUT_MS

        /** Long enough for a few rounds of the queue's work, short of a second poll (1 s). */
        const val SETTLE_MS = 300L
        const val START_ID = 11L
        const val RESTORED_ID = 21L
        const val SEEDED_ID = 31L
        const val OLD_ID = 41L
        val SUCCEEDED = FakeDownloader.SUCCEEDED

        fun episode(number: Int, runtimeTicks: Long = 0L) =
            Episode(
                id = UUID.randomUUID().toString().toItemId(),
                name = "Episode $number",
                originalTitle = null,
                overview = "",
                indexNumber = number,
                indexNumberEnd = null,
                parentIndexNumber = 1,
                sources = emptyList(),
                played = false,
                favorite = false,
                canPlay = true,
                canDownload = true,
                runtimeTicks = runtimeTicks,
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
    }
}
