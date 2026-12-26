package dev.jdtech.jellyfin.application.downloads.service

import dev.jdtech.jellyfin.application.catalog.service.DataChangeEvents
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadFailureNotice
import dev.jdtech.jellyfin.application.downloads.port.DownloadPump
import dev.jdtech.jellyfin.application.downloads.port.DownloadQueueTexts
import dev.jdtech.jellyfin.application.downloads.port.DownloadSettings
import dev.jdtech.jellyfin.application.downloads.port.DownloadSources
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.DownloadText
import dev.jdtech.jellyfin.application.downloads.port.Downloader
import dev.jdtech.jellyfin.application.downloads.port.StoredSource
import dev.jdtech.jellyfin.application.server.port.ServerAvailability
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFailure
import dev.jdtech.jellyfin.testing.asItemId
import dev.jdtech.jellyfin.testing.fakeProxy
import dev.jdtech.jellyfin.testing.kotlinName
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.fail
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/*
 * #970, ADR 0003 step 4: the queue tests run the queue in the virtual time of `runTest`. The queue
 * gets the test's scheduler for its dispatcher, `backgroundScope` for its scope (cancelled when the
 * test ends, so no pump outlives it) and clocks that read the scheduler's time. A test waits by
 * moving that time on, so a backoff of minutes takes no real time and no test sleeps.
 *
 * Step 6: the queue is a service of `application`, and these are plain JVM tests. Its Android side
 * (the pump service, the notification, the words) is faked here: the words by [TestQueueTexts], the
 * notices by [RecordedNotices], and the stored source rows by [queueSources].
 */

/**
 * A start that failed for want of the server, as the downloader reports it. The queue shows
 * [TestQueueTexts.START_ERROR] for it.
 */
internal val START_FAILED = DownloadStart.Failed(DownloadFailure.StartError(IOException("gone")))

/** The wall clock the queue reads in a test: a fixed date plus the virtual time. */
internal fun TestScope.wallClock(): Long = WALL_CLOCK_START_MS + testScheduler.currentTime

/** The monotonic clock (ns) the queue reads in a test. It starts above 0, which means "never". */
internal fun TestScope.monotonicClock(): Long = (1 + testScheduler.currentTime) * 1_000_000L

/** A queue as Hilt builds it, but with its clocks, dispatcher and scope in this test's time. */
internal fun TestScope.queueInVirtualTime(
    downloader: Downloader,
    settings: DownloadSettings,
    downloadSources: DownloadSources,
    connectivity: NetworkConnectivity? = null,
    serverAvailability: ServerAvailability = ServerAvailability.NONE,
    failureNotice: DownloadFailureNotice = DownloadFailureNotice {},
    wallClockOffsetMs: () -> Long = { 0L },
): DownloadQueue {
    val test = this
    return DownloadQueue(
        downloader = downloader,
        settings = settings,
        downloadSources = downloadSources,
        pump = DownloadPump {},
        failureNotice = failureNotice,
        texts = TestQueueTexts,
        dataChanges = DataChangeEvents(),
        connectivity = connectivity ?: AlwaysOnline,
        serverAvailability = serverAvailability,
        wallClock = { test.wallClock() + wallClockOffsetMs() },
        monotonicClock = { test.monotonicClock() },
        io = StandardTestDispatcher(testScheduler),
        scope = backgroundScope,
    )
}

/**
 * Lets the queue work, [stepMs] of virtual time at a time, until [condition] holds, and fails with
 * [message] once [timeoutMs] of virtual time have passed without it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.runQueueUntil(
    message: () -> String,
    timeoutMs: Long = QUEUE_TIMEOUT_MS,
    stepMs: Long = 10L,
    condition: () -> Boolean,
) {
    runQueueWhile(timeoutMs, stepMs) { !condition() }
    if (!condition()) fail(message())
}

/**
 * Lets the queue work, [stepMs] of virtual time at a time, for as long as [condition] holds, but no
 * longer than [timeoutMs] of virtual time. The caller checks the outcome.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.runQueueWhile(
    timeoutMs: Long = QUEUE_TIMEOUT_MS,
    stepMs: Long = 10L,
    condition: () -> Boolean,
) {
    val deadline = testScheduler.currentTime + timeoutMs
    runCurrent()
    while (condition() && testScheduler.currentTime < deadline) {
        advanceTimeBy(stepMs)
        runCurrent()
    }
}

/** Lets the queue work for [ms] of virtual time, as a real-time test slept. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.letQueueRun(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private object AlwaysOnline : NetworkConnectivity {
    override fun isOnline() = true

    override fun isMetered() = false

    override fun isRoaming() = false
}

/** How long a test waits for the queue, in virtual time: the real-time tests waited 5 to 8 s. */
internal const val QUEUE_TIMEOUT_MS = 8_000L

/** 2026-01-01, so the times the queue stores look like times. */
private const val WALL_CLOCK_START_MS = 1_767_225_600_000L

/**
 * The words the queue shows in a test: one resource id per reason, with the reason's numbers as its
 * arguments. `DownloadFailureTextTest` in `downloads` checks the real words of each reason.
 */
internal object TestQueueTexts : DownloadQueueTexts {
    const val START_ERROR = 1
    const val STORAGE_UNAVAILABLE = 2
    const val NOT_ENOUGH_STORAGE = 3
    const val DOWNLOADING_ERROR = 4
    const val NO_SOURCES = 5
    const val SERVER_REFUSED = 6
    const val VERSION_GONE = 7

    override fun failureText(reason: DownloadFailure): DownloadText =
        when (reason) {
            is DownloadFailure.NotEnoughStorage ->
                DownloadText.Resource(NOT_ENOUGH_STORAGE, reason.neededBytes, reason.availableBytes)
            DownloadFailure.StorageUnavailable -> DownloadText.Resource(STORAGE_UNAVAILABLE)
            DownloadFailure.NoSources -> DownloadText.Resource(NO_SOURCES)
            DownloadFailure.VersionGone -> DownloadText.Resource(VERSION_GONE)
            is DownloadFailure.StartError -> DownloadText.Resource(START_ERROR)
            is DownloadFailure.ServerRefused ->
                DownloadText.Resource(SERVER_REFUSED, reason.httpStatus)
            DownloadFailure.DownloadingError -> DownloadText.Resource(DOWNLOADING_ERROR)
        }
}

/**
 * The failure notices the queue gave, one item per notice. `DownloadQueueAndroidTest` in
 * `downloads` checks the notification each one becomes.
 */
internal class RecordedNotices : DownloadFailureNotice {
    val items = CopyOnWriteArrayList<Item>()

    override fun notifyFailed(item: Item) {
        items.add(item)
    }
}

/**
 * The source rows the queue reads ([DownloadSources.sources], for a remove: none unless given) and
 * the Smart Downloads claim it makes ([DownloadSources.clearSmartQueued]: fails the test unless
 * given). The queue calls nothing else of the store; a call to anything else fails the test.
 */
internal fun queueSources(
    sources: (ItemId) -> List<StoredSource> = { emptyList() },
    onClearSmartQueued: (ItemId) -> Unit = {
        throw NotImplementedError("DownloadSources.clearSmartQueued")
    },
): DownloadSources =
    fakeProxy(DownloadSources::class.java.classLoader, arrayOf(DownloadSources::class.java)) {
        _,
        method,
        args ->
        when (method.kotlinName) {
            "sources" -> sources(args!![0].asItemId())
            "clearSmartQueued" -> onClearSmartQueued(args!![0].asItemId())
            else -> throw NotImplementedError("DownloadSources.${method.kotlinName}")
        }
    }
        as DownloadSources

/** A store the queue must not touch in a test: every call fails it. */
internal fun unusedSources(): DownloadSources =
    fakeProxy(DownloadSources::class.java.classLoader, arrayOf(DownloadSources::class.java)) {
        _,
        method,
        _ ->
        throw NotImplementedError("DownloadSources.${method.kotlinName}")
    }
        as DownloadSources
