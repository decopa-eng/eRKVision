package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.downloads.port.DownloadQueueLog
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.testing.FakeDownloader
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaStreamRetrySchedulerTest {
    @Test fun cooldownAndOwnershipAreIndependent() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        assertFalse(admission.reserve(1, 90_000))
        assertTrue(admission.reserve(2, 90_000))
        admission.complete(1)
        assertTrue(admission.reserve(1, 90_000))
        admission.complete(1)
        assertFalse(admission.reserve(1, 119_999))
        assertTrue(admission.reserve(1, 120_000))
    }

    @Test fun pruningDoesNotReleaseAnExecutingRequest() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        admission.retainActive(emptySet())
        assertFalse(admission.reserve(1, 90_000))
        admission.complete(1)
        assertTrue(admission.reserve(1, 90_000))
    }

    @Test fun inactiveCompletedTransferDoesNotKeepCooldown() {
        val admission = MediaStreamRetryAdmission()
        assertTrue(admission.reserve(1, 0))
        assertTrue(admission.reserve(2, 0))
        admission.complete(1)
        admission.complete(2)
        admission.retainActive(setOf(2))
        assertTrue(admission.reserve(1, 1))
        assertFalse(admission.reserve(2, 1))
    }

    @Test fun concurrentAdmissionHasExactlyOneWinner() {
        val admission = MediaStreamRetryAdmission()
        val workers = Executors.newFixedThreadPool(8)
        try {
            repeat(40) { round ->
                val start = CountDownLatch(1)
                val id = round.toLong()
                val attempts = List(8) {
                    workers.submit<Boolean> {
                        check(start.await(5, TimeUnit.SECONDS))
                        admission.reserve(id, 0)
                    }
                }
                start.countDown()
                assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
                admission.complete(id)
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun staleEligibilitySkipsPortAndLaterRetryCanRun() = runTest {
        val item = fixture()
        val downloader = FakeDownloader()
        val scheduler = MediaStreamRetryScheduler(
            backgroundScope, StandardTestDispatcher(testScheduler), downloader, DownloadQueueLog.NONE,
        )
        var running = true
        scheduler.schedule(item, 1, 0) { running }
        running = false
        runCurrent()
        assertTrue(downloader.mediaStreamRetries.isEmpty())
        running = true
        scheduler.schedule(item, 1, 29_999) { running }
        runCurrent()
        assertTrue(downloader.mediaStreamRetries.isEmpty())
        scheduler.schedule(item, 1, 30_000) { running }
        runCurrent()
        assertEquals(listOf(item.id), downloader.mediaStreamRetries.toList())
    }

    @Test fun failureAndCancellationReleaseOwnershipWithoutLoggingCancellation() = runTest {
        val item = fixture()
        val warnings = mutableListOf<Throwable?>()
        val failure = IOException("synthetic retry failure")
        var calls = 0
        val downloader = object : FakeDownloader() {
            override suspend fun retryFailedMediaStreams(item: Item, downloadId: Long?) {
                when (++calls) {
                    1 -> throw failure
                    2 -> throw CancellationException("synthetic cancellation")
                }
                super.retryFailedMediaStreams(item, downloadId)
            }
        }
        val log = object : DownloadQueueLog by DownloadQueueLog.NONE {
            override fun warn(error: Throwable?, message: String) { warnings.add(error) }
        }
        val scheduler = MediaStreamRetryScheduler(
            backgroundScope, StandardTestDispatcher(testScheduler), downloader, log,
        )
        scheduler.schedule(item, 1, 0) { true }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(listOf<Throwable?>(failure), warnings)
        scheduler.schedule(item, 1, 30_000) { true }
        runCurrent()
        assertEquals(2, calls)
        assertEquals(listOf<Throwable?>(failure), warnings)
        scheduler.schedule(item, 1, 60_000) { true }
        runCurrent()
        assertEquals(3, calls)
        assertEquals(listOf(item.id), downloader.mediaStreamRetries.toList())
    }

    private fun fixture() = Episode(
        id = "retry-fixture".toItemId(),
        name = "Retry fixture",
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
        seriesId = "retry-series".toItemId(),
        seriesName = "Fixture series",
        seasonId = "retry-season".toItemId(),
        seasonName = "Fixture season",
        communityRating = null,
        people = emptyList(),
        missing = false,
        images = ItemImages(),
        chapters = emptyList(),
        trickplayInfo = null,
    )

}
